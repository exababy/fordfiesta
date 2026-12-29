package com.fiesta.obd

/** BCM'yi yalnızca okuyarak tarar. Her bulgu [log] ile kayda geçer. */
class BcmScanner(
    private val elm: Elm327,
    private val log: (String) -> Unit,
    private val cancelled: () -> Boolean,
    /** Taramayı durduracak bir sebep (ör. araç hareketli) varsa açıklaması. */
    private val stopReason: () -> String?,
    private val progress: (Progress) -> Unit,
) {
    data class Progress(val done: Int, val total: Int, val found: Int, val text: String?, val etaSeconds: Long?)
    class Stopped(message: String) : Exception(message)

    private var found = 0

    /** Modüller, BCM arıza kodları ve bilinen kimlik/ayar aralıkları. */
    fun quick(): Int {
        checkParked()
        for (m in Modules.ALL) {
            if (cancelled()) throw Stopped("Durduruldu")
            elm.select(m)
            // Ret cevabı da modülün orada olduğunu gösterir.
            val r = elm.request(0x22, 0xF1, 0x11)
            say("${m.name}: ${if (r is Reply.Failure) "cevap yok (${r.reason})" else "VAR"}")
        }
        elm.select(Modules.BCM)
        if (elm.request(0x22, 0xF1, 0x11) is Reply.Failure) {
            val before = found
            searchAddresses()
            throw Stopped("BCM bilinen adreste (726) cevap vermedi. Bu hatta ${found - before} adres cevap verdi, liste aşağıda.")
        }
        when (val r = elm.request(0x19, 0x02, 0xFF)) {
            is Reply.Data -> r.messages.flatMap(Dtc::parseUds).let { codes ->
                say("BCM arıza kodları: ${codes.ifEmpty { listOf("yok") }.joinToString()}")
            }
            is Reply.Negative -> say("BCM arıza kodları: reddedildi (%02X)".format(r.code))
            is Reply.Failure -> say("BCM arıza kodları: ${r.reason}")
        }
        range((0xF100..0xF1FF) + (0xDE00..0xDEFF)) {}
        return found
    }

    /** 0000–FFFF arası her numara. [checkpoint] kaldığı yerden devam için çağrılır. */
    fun full(start: Int, checkpoint: (Int) -> Unit): Int {
        range((start..0xFFFF).toList(), checkpoint)
        return found
    }

    private fun range(dids: List<Int>, checkpoint: (Int) -> Unit) {
        val started = System.nanoTime()
        var silent = 0
        elm.quiet = true
        try {
            for ((i, did) in dids.withIndex()) {
                if (cancelled()) { checkpoint(did); throw Stopped("Durduruldu") }
                if (i % 200 == 0) { checkpoint(did); checkParked(); elm.select(Modules.BCM) }
                if (did == VIN) continue // şasi numarası kayda girmesin

                var r = read(did)
                if (r is Reply.Failure) r = read(did)
                when (r) {
                    is Reply.Data -> hit(did, r.messages.first().drop(3).toByteArray().hex())
                    is Reply.Negative -> if (r.code != NOT_SUPPORTED) hit(did, "RET %02X %s".format(r.code, reason(r.code)))
                    is Reply.Failure -> log("DID %04X HATA: %s".format(did, r.reason))
                }
                silent = if (r is Reply.Failure) silent + 1 else 0
                if (silent >= 10) {
                    checkpoint((did - 9).coerceAtLeast(0))
                    throw Stopped("BCM cevap vermiyor. Kontak açık mı, anahtar HS konumunda mı?")
                }
                if (i % 10 == 9 || i == dids.lastIndex) {
                    val perItem = (System.nanoTime() - started) / (i + 1)
                    progress(Progress(i + 1, dids.size, found, null, perItem * (dids.size - i - 1) / 1_000_000_000))
                }
            }
        } finally {
            elm.quiet = false
        }
    }

    private fun read(did: Int) = elm.request(0x22, did shr 8, did and 0xFF)

    private fun checkParked() { stopReason()?.let { throw Stopped(it) } }

    /** BCM bilinen adreste değilse hattaki bütün teşhis adreslerine kim olduklarını sorar. */
    private fun searchAddresses() {
        val addresses = (0x700..0x7F7).filter { it and 0x8 == 0 && it != AIRBAG }
        for ((i, a) in addresses.withIndex()) {
            if (cancelled()) throw Stopped("Durduruldu")
            elm.select(Module("%03X".format(a), a))
            val r = elm.request(0x22, 0xF1, 0x11)
            if (r !is Reply.Failure) {
                val id = (r as? Reply.Data)?.messages?.first()?.drop(3)?.map { it.u().toChar() }?.filter { it in ' '..'~' }?.joinToString("")
                found++
                say("Adres %03X cevap verdi %s".format(a, id.orEmpty()))
            }
            progress(Progress(i + 1, addresses.size, found, null, null))
        }
    }

    private fun hit(did: Int, value: String) {
        found++
        say("DID %04X = %s".format(did, value))
    }

    private fun say(text: String) {
        log(text)
        progress(Progress(-1, -1, found, text, null))
    }

    private fun reason(code: Int) = when (code) {
        0x22 -> "(şartlar uygun değil)"
        0x33 -> "(güvenlik erişimi gerekli)"
        0x7F, 0x7E -> "(bu oturumda desteklenmiyor)"
        0x11, 0x12 -> "(servis desteklenmiyor)"
        else -> ""
    }

    private companion object {
        const val VIN = 0xF190
        const val AIRBAG = 0x737
        const val NOT_SUPPORTED = 0x31
    }
}
