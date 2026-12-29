package com.fiesta.obd

import java.io.File

/** Kullanıcının denemede gördüğü şey. Şovlar yalnızca [light] olanları kullanır. */
enum class Kind(val title: String, val light: Boolean) {
    LEFT("Sol sinyal", true),
    RIGHT("Sağ sinyal", true),
    PARK("Park / gündüz farı", true),
    LOW("Kısa far", true),
    HIGH("Uzun far", true),
    FOG_FRONT("Ön sis", true),
    FOG_REAR("Arka sis", true),
    BRAKE("Stop lambası", true),
    REVERSE("Geri vites lambası", true),
    CABIN("İç aydınlatma", true),
    HORN("Korna", false),
    OTHER("Başka bir şey (şovda kullanma)", false),
}

/** BCM'nin tanıdığı bir çıkış. [size]: komuta eklenecek değer baytı sayısı. */
data class Output(val did: Int, val size: Int, val pattern: Int = 0, val kind: Kind? = null) {
    fun payload() = IntArray(size) { PATTERNS[pattern] }

    companion object {
        /** "Aç" değeri modüle göre değişir: 1, tam (FF) ya da yüzde 100 (64). */
        val PATTERNS = listOf(0x01, 0xFF, 0x64)
    }
}

class OutputStore(private val file: File) {
    fun load(): List<Output> = runCatching {
        file.readLines().filter { it.isNotBlank() }.map {
            val (did, size, pattern, kind) = it.split(';')
            Output(did.toInt(16), size.toInt(), pattern.toInt(), Kind.entries.firstOrNull { k -> k.name == kind })
        }
    }.getOrDefault(emptyList())

    /** Aynı numara varsa yenisiyle değişir. */
    fun put(output: Output) {
        val all = (load().filter { it.did != output.did } + output).sortedBy { it.did }
        file.parentFile?.mkdirs()
        file.writeText(all.joinToString("\n") { "%04X;%d;%d;%s".format(it.did, it.size, it.pattern, it.kind?.name ?: "-") })
    }
}

/**
 * BCM'nin hangi çıkış numaralarını tanıdığını bulur.
 *
 * Yalnızca "kontrolü modüle geri bırak" (2F .. 00) gönderir: numara varsa olumlu cevap gelir,
 * ama hiçbir çıkış çalıştırılmaz.
 */
class OutputFinder(
    private val elm: Elm327,
    private val log: (String) -> Unit,
    private val stopReason: () -> String?,
    private val progress: (BcmScanner.Progress) -> Unit,
) {
    fun run(dids: List<Int>, start: Int, checkpoint: (Int) -> Unit, onFound: (Output) -> Unit): Int {
        elm.select(Modules.BCM)
        if (elm.request(0x22, 0xF1, 0x11) is Reply.Failure)
            throw BcmScanner.Stopped("BCM cevap vermedi. Ağ MS seçili ve cihazın anahtarı MS konumunda mı?")
        log("Genişletilmiş oturum: ${elm.extendedSession()}")

        val started = System.nanoTime()
        val refusals = mutableMapOf<Int, Int>()
        var found = 0
        var silent = 0
        elm.quiet = true
        try {
            for (i in start until dids.size) {
                if (i % 100 == 0 || i == start) {
                    checkpoint(i)
                    stopReason()?.let { throw BcmScanner.Stopped(it) }
                    elm.select(Modules.BCM)
                }
                stopRequested(i, checkpoint)
                val did = dids[i]
                when (val r = elm.releaseOutput(did)) {
                    is Reply.Data -> {
                        found++
                        // 6F numara(2) 00 [durum baytları]
                        val size = (r.messages.first().size - 4).coerceIn(1, 4)
                        report("ÇIKIŞ %04X bulundu (%s)".format(did, r.messages.first().hex()), found)
                        onFound(Output(did, size))
                    }
                    is Reply.Negative -> when (r.code) {
                        0x31 -> Unit
                        0x11, 0x7F -> throw BcmScanner.Stopped("BCM çıkış kontrolüne izin vermiyor (kod %02X). Bu yolla ışık yönetilemez.".format(r.code))
                        else -> {
                            val n = (refusals[r.code] ?: 0) + 1
                            refusals[r.code] = n
                            if (n <= 40) report("%04X reddedildi, kod %02X".format(did, r.code), found)
                            if (n == 200 && found == 0) {
                                checkpoint(0)
                                throw BcmScanner.Stopped("BCM her numarayı %02X koduyla reddediyor. Kaydı gönder.".format(r.code))
                            }
                        }
                    }
                    is Reply.Failure -> log("%04X HATA: %s".format(did, r.reason))
                }
                silent = if (elm.lastFailed) silent + 1 else 0
                if (silent >= 10) {
                    checkpoint((i - 9).coerceAtLeast(0))
                    throw BcmScanner.Stopped("BCM sustu. Kontak açık mı?")
                }
                if (i % 20 == 19 || i == dids.lastIndex) {
                    val each = (System.nanoTime() - started) / (i - start + 1)
                    progress(BcmScanner.Progress(i + 1, dids.size, found, null, each * (dids.size - i - 1) / 1_000_000_000))
                }
            }
        } finally {
            elm.quiet = false
            runCatching { elm.defaultSession() }
        }
        return found
    }

    var cancelled: () -> Boolean = { false }

    private fun stopRequested(i: Int, checkpoint: (Int) -> Unit) {
        if (cancelled()) { checkpoint(i); throw BcmScanner.Stopped("Durduruldu. Sonra kaldığı yerden devam eder.") }
    }

    private fun report(text: String, found: Int) {
        log(text)
        progress(BcmScanner.Progress(-1, -1, found, text, null))
    }

    companion object {
        /** 0000–FFFF arasının tamamı; sıralama yalnızca bir tahmindir. */
        val ORDER: List<Int> = listOf(0x4, 0x7, 0xD, 0x0, 0x1, 0x2, 0x3, 0x5, 0x6, 0x8, 0x9, 0xA, 0xB, 0xC, 0xE, 0xF)
            .flatMap { (it shl 12)..((it shl 12) + 0xFFF) }
    }
}

/** Işık şovu: verilen adımda hangi ışıkların yanacağını söyler. */
enum class Show(val title: String, private val frame: (Int, List<Output>) -> List<Output>) {
    BOUNCE("Sekme", { step, all -> all.filter { (it.side() == Kind.LEFT) == (step % 2 == 0) } }),
    WAVE("Dalga", { step, all ->
        val path = all.indices + all.indices.reversed().drop(1).dropLast(1)
        listOf(all[path[step % path.size]])
    }),
    CHASE("Baştan sona", { step, all -> listOf(all[step % all.size]) }),
    RISE("Yükseliş", { step, all -> all.take(step % (all.size + 1)) }),
    PARTY("Partiyi başlat", { step, all -> all.filterIndexed { i, _ -> (i + step) % 2 == 0 || step % 8 == 7 } }),
    CABIN("Kabin flaşı", { step, all -> all.filter { it.kind == Kind.CABIN && step % 2 == 0 } });

    fun lights(step: Int, outputs: List<Output>): List<Output> {
        val usable = outputs.filter { it.kind?.light == true }.sortedBy { it.kind }
        return if (usable.isEmpty()) emptyList() else frame(step, usable)
    }

    companion object {
        /** Ampul ve röleler için yavaş; ayrıca saniyede 3 yanıp sönmenin altında kalır. */
        const val STEP_MS = 400L
        const val MAX_MS = 60_000L

        /** Sinyaller kendi yanında, diğerleri sırayla sol/sağ grupta. */
        private fun Output.side() = when (kind) {
            Kind.LEFT -> Kind.LEFT
            Kind.RIGHT -> Kind.RIGHT
            else -> if ((kind?.ordinal ?: 0) % 2 == 0) Kind.LEFT else Kind.RIGHT
        }
    }
}
