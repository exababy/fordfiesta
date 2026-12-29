package com.fiesta.obd

import java.io.IOException

sealed class Reply {
    /** Araçtan gelen tam mesaj(lar), servis baytı dahil. */
    data class Data(val messages: List<ByteArray>) : Reply()

    /** Modül isteği reddetti (7F servis kod). */
    data class Negative(val code: Int) : Reply()

    /** Hatta cevap yok ya da ELM327 hata bildirdi. */
    data class Failure(val reason: String) : Reply()
}

/** Bir modülün teşhis adresi. Ford'da cevap adresi istek adresi + 8'dir. */
data class Module(val name: String, val address: Int)

/**
 * ELM327 komut katmanı.
 *
 * GÜVENLİK: Araca yalnızca [READ_ONLY_SERVICES] içindeki okuma servisleri gönderilebilir.
 * Yazma, sıfırlama, çıkış kontrolü ve kod silme servisleri [request] tarafından reddedilir.
 */
class Elm327(private val transport: Transport, private val log: (String) -> Unit) {
    /** Uzun taramada kaydı şişirmemek için ham trafiği yazmaz. */
    var quiet = false
    private var target: Module? = null

    /** Doğru hızı bulur, cihazı hazırlar ve sürüm yazısını döner. */
    fun connect(cancelled: () -> Boolean = { false }): String {
        transport.open()
        val version = detect(cancelled)
        for (c in listOf("ATD", "ATE0", "ATL0", "ATS0", "ATH0", "ATCAF1", "ATAT1", "ATST32")) at(c)
        at("ATSP6") // Ford HS-CAN: 11 bit, 500 kbit/s
        target = null
        return version
    }

    private fun detect(cancelled: () -> Boolean): String {
        for (baud in transport.baudRates) {
            if (cancelled()) throw IOException("Bağlantı iptal edildi")
            try {
                transport.setBaud(baud)
            } catch (e: IOException) {
                log("$baud: ${e.message}")
                continue
            }
            // Yarım kalmış bir komut varsa boş satır onu sonlandırır.
            exchange("", 400)
            val answer = exchange("ATI", 1000) ?: continue
            val line = lines(answer).firstOrNull { it.contains("ELM", true) || it.contains("OBD", true) }
            if (line != null) {
                log("Cihaz bulundu: $line, hız $baud")
                return "$line · $baud"
            }
        }
        throw IOException("USB açıldı ama ELM327 cevap vermedi. OBD ucu araca takılı mı?")
    }

    fun voltage(): Double? = at("ATRV").let { Regex("""\d+\.\d+""").find(it)?.value?.toDoubleOrNull() }

    fun select(module: Module) {
        if (target == module) return
        val tx = "%03X".format(module.address)
        target = null
        at("ATSH$tx")
        at("ATCRA%03X".format(module.address + 8))
        // Uzun cevaplarda "devam et" mesajı da doğru modüle gitmeli.
        at("ATFCSH$tx")
        at("ATFCSD300000")
        at("ATFCSM1")
        target = module
    }

    fun request(vararg bytes: Int): Reply {
        require(bytes.isNotEmpty() && bytes[0] in READ_ONLY_SERVICES) {
            "Yalnızca okuma servislerine izin var"
        }
        val command = bytes.joinToString("") { "%02X".format(it) }
        val raw = exchange(command, 5000) ?: return Reply.Failure("Zaman aşımı")
        return parse(raw, bytes[0])
    }

    private fun at(command: String): String = exchange(command, 1500).orEmpty()

    /** Komutu gönderir, '>' gelene kadar okur. Süre dolarsa null döner. */
    private fun exchange(command: String, timeoutMs: Long): String? {
        transport.write((command + "\r").toByteArray(Charsets.US_ASCII))
        val text = StringBuilder()
        val deadline = System.nanoTime() + timeoutMs * 1_000_000
        while (true) {
            val left = (deadline - System.nanoTime()) / 1_000_000
            if (left <= 0) break
            for (b in transport.read(left.coerceAtMost(500).toInt())) if (b.toInt() != 0) text.append((b.toInt() and 0xFF).toChar())
            val end = text.indexOf('>')
            if (end >= 0) {
                val answer = text.substring(0, end)
                trace(command, answer)
                return answer
            }
        }
        trace(command, "$text [ZAMAN AŞIMI]")
        // Geç gelen cevap sonraki komutun cevabı sanılmasın.
        repeat(20) { if (transport.read(200).isEmpty()) return null }
        return null
    }

    private fun trace(command: String, answer: String) {
        if (!quiet) log("> $command  < ${lines(answer).joinToString(" | ").filter { it in ' '..'~' }}")
    }

    companion object {
        /** 01 canlı veri, 03/07 arıza kodu, 19 modül arıza kodu, 22 veri okuma. */
        val READ_ONLY_SERVICES = setOf(0x01, 0x03, 0x07, 0x19, 0x22)

        private val HEX = Regex("[0-9A-F]+")
        private val LENGTH = Regex("[0-9A-F]{3}")
        private val FRAME = Regex("([0-9A-F]):([0-9A-F]*)")

        private fun lines(raw: String) = raw.split('\r', '\n').map { it.trim() }.filter { it.isNotEmpty() }

        fun parse(raw: String, service: Int): Reply {
            val messages = mutableListOf<ByteArray>()
            var length = 0
            var long: StringBuilder? = null
            var problem: String? = null

            fun finishLong() {
                val hex = long ?: return
                long = null
                if (hex.length >= length * 2) messages += bytes(hex.substring(0, length * 2))
                else problem = "Eksik cevap"
            }

            for (original in lines(raw)) {
                val line = original.replace(" ", "").uppercase()
                val frame = FRAME.matchEntire(line)
                when {
                    line.startsWith("SEARCHING") -> Unit
                    frame != null -> long?.append(frame.groupValues[2])
                    LENGTH.matches(line) -> { finishLong(); length = line.toInt(16); long = StringBuilder() }
                    HEX.matches(line) && line.length % 2 == 0 -> { finishLong(); messages += bytes(line) }
                    else -> problem = original
                }
            }
            finishLong()

            val good = messages.filter { it.isNotEmpty() && it[0].u() == service + 0x40 }
            if (good.isNotEmpty()) return Reply.Data(good)
            // 0x78 "bekle" demektir; asıl cevap sonradan gelir, en son koda bakılır.
            messages.lastOrNull { it.size >= 3 && it[0].u() == 0x7F && it[1].u() == service }
                ?.let { return Reply.Negative(it[2].u()) }
            return Reply.Failure(problem ?: "Cevap yok")
        }

        private fun bytes(hex: String) = ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }
}

fun Byte.u() = toInt() and 0xFF
fun ByteArray.hex() = joinToString(" ") { "%02X".format(it) }
