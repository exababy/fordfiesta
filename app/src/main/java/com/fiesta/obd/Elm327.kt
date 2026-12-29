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
 * 125 kbit/s'yi ayarlamanın yolları. Kopya cihazlar bazılarına OK deyip uygulamıyor; hangisinin
 * işlediği HS hattında dinlenerek ölçülür. 81: 11 bit, ISO 15765 biçimi; 04: 500/4 = 125 kbit/s.
 */
enum class MsSetup(val title: String, val protocol: List<String>, val stored: Boolean = false) {
    DIRECT("A", listOf("ATPB8104", "ATSPB")),
    SWAPPED("B", listOf("ATSPB", "ATPB8104", "ATPC")),
    AGAIN("C", listOf("ATSPB", "ATPB8104", "ATSPB")),
    TRIED("D", listOf("ATPB8104", "ATTPB")),
    VARIABLE("E", listOf("ATPBC104", "ATSPB")),
    // Ayar cihazın hafızasından okunur; önce Elm327.writeStored(WANTED) gerekir.
    STORED("F", listOf("ATSPB"), true),
    STORED_TRIED("G", listOf("ATTPB"), true),
    STORED_C("H", listOf("ATSPC"), true);

    companion object {
        /** ELMConfig/FF2 rehberlerindeki 2A, 2C, 2D değerleri; 2E/2F aynısının protokol C'si. */
        val WANTED = mapOf("2A" to "38 N", "2C" to "81 N", "2D" to "04 N", "2E" to "81 N", "2F" to "04 N")
    }
}

/**
 * ELM327 komut katmanı.
 *
 * GÜVENLİK: [request] yalnızca [READ_ONLY_SERVICES] içindeki okuma servislerini gönderir.
 * Bunun dışında araca gidebilenler alttaki dar kapsamlı işlevlerdir: teşhis oturumu, geçici çıkış
 * kontrolü (yalnızca BCM) ve arıza kodu silme. Kalıcı ayar yazma, modül sıfırlama, güvenlik
 * erişimi ve yazılım yükleme servisleri bilerek yoktur.
 */
class Elm327(private val transport: Transport, private val log: (String) -> Unit) {
    /** Uzun taramada kaydı şişirmemek için ham trafiği yazmaz. */
    var quiet = false
    private var target: Module? = null
    private var fastMisses = 0

    /** Son istek hatta cevapsız mı kaldı? */
    var lastFailed = false; private set

    /** Doğru hızı bulur, cihazı hazırlar ve sürüm yazısını döner. */
    fun connect(cancelled: () -> Boolean = { false }): String {
        val version = open(cancelled)
        setup()
        use(Network.HS)
        return version
    }

    /**
     * Uygulama bağlıyken kapanırsa cihaz veya USB çipi ilk açılışta sessiz kalabiliyor. Bu yüzden
     * bütün hızları gezmeden önce hattı kapatıp açarak en olası hız yeniden denenir.
     */
    private fun open(cancelled: () -> Boolean): String {
        val usual = transport.baudRates.take(1)
        repeat(3) {
            transport.open()
            detect(usual, cancelled)?.let { return it }
            log("Cevap yok, USB yeniden açılıyor")
            transport.close()
            Thread.sleep(300)
        }
        transport.open()
        return detect(transport.baudRates.drop(1), cancelled)
            ?: throw IOException("USB açıldı ama OBD cihazı cevap vermedi. OBD ucu araca tam takılı mı? USB'yi çıkarıp takarak yeniden dene.")
    }

    private fun detect(bauds: List<Int>, cancelled: () -> Boolean): String? {
        for (baud in bauds) {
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
        return null
    }

    private fun setup() {
        for (c in listOf("ATD", "ATE0", "ATL0", "ATS0", "ATH0", "ATCAF1", "ATAT1", "ATST32")) at(c)
    }

    /** Hatta kendiliğinden akan mesajlar. */
    data class Traffic(val count: Int, val ids: Set<String>, val problem: String?, val replies: String)

    /** Cihazı baştan başlatır; CAN hatasından sonra takılı kalan kopyaları da toparlar. */
    fun reset() {
        target = null
        fastMisses = 0
        if (exchange("ATZ", 4000) == null && exchange("ATZ", 4000) == null) throw IOException("OBD cihazı sıfırlandıktan sonra cevap vermedi. USB'yi çıkarıp tak.")
        setup()
    }

    /**
     * [protocol] ayarıyla hattı yalnızca dinler, araca hiçbir şey göndermez. Dinleme hatayla
     * kesilirse süre dolana kadar yeniden başlatılır. Sonrasında [reset] ya da [use] çağrılmalıdır.
     */
    fun listen(protocol: List<String>, forMs: Long): Traffic {
        target = null
        for (c in listOf("ATH1", "ATCAF0")) at(c)
        val replies = (protocol + "ATDP").joinToString(" ") { lines(at(it)).lastOrNull() ?: "-" }
        val text = StringBuilder()
        val end = System.nanoTime() + forMs * 1_000_000
        while (System.nanoTime() < end) {
            transport.write("ATMA\r".toByteArray())
            val part = StringBuilder()
            while (System.nanoTime() < end && '>' !in part) for (b in transport.read(200)) part.append(b.u().toChar())
            // Herhangi bir karakter dinlemeyi bitirir.
            if ('>' !in part) exchange("", 1500)
            text.append(part).append('\r')
        }
        val all = lines(text.toString().replace(">", ""))
        val frames = all.map { it.replace(" ", "") }.filter { it.length >= 5 && HEX.matches(it) }
        val traffic = Traffic(frames.size, frames.map { it.take(3) }.toSortedSet(), all.firstOrNull { "ERROR" in it || "FULL" in it || "UNABLE" in it }, replies)
        log("DİNLEME ${protocol.joinToString("+")}: ${frames.size} mesaj, cevap: $replies, sorun: ${traffic.problem ?: "yok"}, kimlikler: ${traffic.ids.joinToString(" ")}")
        for (c in listOf("ATH0", "ATCAF1")) at(c)
        return traffic
    }

    /** Cihazın kendi hafızasındaki CAN ayarları: numara -> "değer N/F" (N açık, F kapalı). */
    fun readStored(): Map<String, String> {
        val all = at("ATPPS", 4000)
        return MsSetup.WANTED.keys.mapNotNull { n ->
            Regex("$n:\\s*([0-9A-F]{2})\\s*([NF])").find(all)?.destructured?.let { (v, on) -> n to "$v $on" }
        }.toMap()
    }

    /** OBD cihazının (aracın değil) hafızasına yazar; [reset] sonrasında geçerli olur. */
    fun writeStored(values: Map<String, String>) {
        for ((n, v) in values) {
            at("ATPP${n}SV${v.take(2)}")
            at("ATPP$n" + if (v.endsWith("N")) "ON" else "OFF")
        }
    }

    /** MS hattı için kullanılacak ayar; [ObdSession] çalışanı bulup buraya yazar. */
    var msSetup = MsSetup.DIRECT

    /** Hattı seçer. Cihazın üzerindeki anahtarı kullanıcı çevirmelidir. */
    fun use(network: Network) {
        target = null
        for (c in if (network == Network.HS) HS_PROTOCOL else msSetup.protocol) at(c)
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
        return send(bytes)
    }

    fun extendedSession() = send(intArrayOf(0x10, 0x03))
    fun defaultSession() = send(intArrayOf(0x10, 0x01))
    fun keepAlive() = send(intArrayOf(0x3E, 0x00))

    /** Çıkışın kontrolünü modüle geri verir; hiçbir şeyi çalıştırmaz. */
    fun releaseOutput(did: Int): Reply {
        requireBcm()
        return send(intArrayOf(0x2F, did shr 8, did and 0xFF, 0x00))
    }

    /** Çıkışı geçici olarak çalıştırır. Oturum bitince modül kendiliğinden normale döner. */
    fun driveOutput(output: Output): Reply {
        requireBcm()
        return send(intArrayOf(0x2F, output.did shr 8, output.did and 0xFF, 0x03) + output.payload())
    }

    fun clearCodes(): Reply =
        if (target == Modules.PCM) send(intArrayOf(0x04)) else send(intArrayOf(0x14, 0xFF, 0xFF, 0xFF))

    private fun requireBcm() = check(target == Modules.BCM) { "Çıkış kontrolü yalnızca BCM için" }

    private fun send(bytes: IntArray): Reply {
        val command = bytes.joinToString("") { "%02X".format(it) }
        // Sondaki "1": tek cevap gelince bekleme. Uzun cevaplarda ve bazı kopya cihazlarda işe
        // yaramaz; o zaman normal biçimde yeniden sorulur.
        if (bytes[0] in FAST_SERVICES && fastMisses < 3) {
            val r = exchange(command + "1", 2000)?.let { parse(it, bytes[0]) }
            val unclear = r == null || (r is Reply.Failure && r.reason != "NO DATA") || r == Reply.Negative(0x78)
            if (!unclear) { fastMisses = 0; return r!!.also { lastFailed = it is Reply.Failure } }
            fastMisses++
        }
        val raw = exchange(command, 5000)
        return (if (raw == null) Reply.Failure("Zaman aşımı") else parse(raw, bytes[0])).also { lastFailed = it is Reply.Failure }
    }

    private fun at(command: String, timeoutMs: Long = 1500): String = exchange(command, timeoutMs).orEmpty()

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

        /** 11 bit, 500 kbit/s */
        val HS_PROTOCOL = listOf("ATSP6")

        private val FAST_SERVICES = setOf(0x01, 0x2F)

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
