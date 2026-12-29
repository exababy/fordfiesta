package com.fiesta.obd

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

/** Komutlara verilen cevapları sırayla döner; gönderilenleri saklar. */
private class ScriptTransport(
    override val baudRates: List<Int> = listOf(38400),
    val reply: (String, Int) -> String?,
) : Transport {
    override val name = "test"
    val sent = mutableListOf<String>()
    private var baud = 0
    private var out = ""
    override fun open() = Unit
    override fun setBaud(baud: Int) { this.baud = baud }
    override fun close() = Unit
    override fun write(data: ByteArray) {
        val c = String(data).trim(); sent += c
        out += reply(c, baud)?.plus("\r\r>") ?: ""
    }
    override fun read(timeoutMs: Int): ByteArray {
        if (out.isEmpty()) Thread.sleep(5)
        // Baytlar parça parça gelir.
        return out.take(3).also { out = out.drop(3) }.toByteArray()
    }
}

class CoreTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun data(raw: String, service: Int) = (Elm327.parse(raw, service) as Reply.Data).messages

    @Test fun `canli veri formulleri`() {
        fun v(m: Metric, raw: String) = m.parse(data(raw, 1).first())!!
        assertEquals(1726.0, v(Metric.RPM, "410C1AF8\r"), 0.0)
        assertEquals(50.0, v(Metric.SPEED, "41 0D 32"), 0.0)
        assertEquals(83.0, v(Metric.COOLANT, "41057B"), 0.0)
        assertNull(Metric.RPM.parse(data("410D32", 1).first()))
        assertNull(Metric.RPM.parse(data("410C1A", 1).first()))
    }

    @Test fun `uzun cevap birlestirilir ve dolgu atilir`() {
        val m = data("014\r0:4902014E4D30\r1:44444444444444\r2:44444444444444\r", 0x09).single()
        assertEquals(20, m.size)
        assertTrue(Elm327.parse("014\r0:4902014E4D30\r", 0x09) is Reply.Failure)
    }

    @Test fun `ret ve hata cevaplari`() {
        assertEquals(Reply.Negative(0x31), Elm327.parse("7F2231\r", 0x22))
        assertEquals(Reply.Negative(0x33), Elm327.parse("7F2278\r7F2233\r", 0x22))
        assertTrue(Elm327.parse("7F2278\r62DE0001\r", 0x22) is Reply.Data)
        assertEquals(Reply.Failure("NO DATA"), Elm327.parse("SEARCHING...\rNO DATA\r", 0x01))
        assertTrue(Elm327.parse("CAN ERROR", 0x01) is Reply.Failure)
        assertTrue(Elm327.parse("", 0x01) is Reply.Failure)
    }

    @Test fun `ariza kodlari`() {
        assertEquals(listOf("P0401", "P0380"), Dtc.parse(data("430204010380", 3).first()))
        assertEquals(listOf("U0100"), Dtc.parse(data("4301C1000000", 3).first()))
        assertEquals(emptyList<String>(), Dtc.parse(data("4300", 3).first()))
        assertEquals(listOf("U0401-68 (geçmişte kalmış, durum 28)"), Dtc.parseUds(data("5902FFC4016828", 0x19).first()))
        assertEquals(listOf("B1234-11 (geçmişte kalmış, durum 08)"), Dtc.parseUds(data("5902FF92341108", 0x19).first()))
    }

    @Test fun `yazma servisleri araca gonderilemez`() {
        val t = ScriptTransport { _, _ -> "OK" }
        val elm = Elm327(t) {}
        for (s in 0..0xFF) if (s !in setOf(0x01, 0x03, 0x07, 0x19, 0x22)) {
            assertThrows(IllegalArgumentException::class.java) { elm.request(s, 0) }
        }
        assertTrue(t.sent.isEmpty())
    }

    @Test fun `dogru hiz bulunur`() {
        val t = ScriptTransport(listOf(38400, 115200)) { c, baud ->
            when { baud != 115200 -> null; c == "ATI" -> "ELM327 v1.4b"; else -> "OK" }
        }
        assertEquals("ELM327 v1.4b · 115200", Elm327(t) {}.connect())
    }

    @Test fun `ilk acilista susan cihaz yeniden acilinca bulunur`() {
        var opens = 0
        val t = ScriptTransport(listOf(38400, 115200)) { c, baud ->
            if (opens < 2 || baud != 38400) null else if (c == "ATI") "ELM327 v1.5" else "OK"
        }
        val counting = object : Transport by t { override fun open() { opens++ } }
        assertEquals("ELM327 v1.5 · 38400", Elm327(counting) {}.connect())
        assertEquals(2, opens)
    }

    @Test fun `cevap vermeyen cihaz anlasilir hata verir`() {
        val e = assertThrows(IOException::class.java) { Elm327(ScriptTransport { _, _ -> null }) {}.connect() }
        assertTrue(e.message!!.contains("cevap vermedi"))
    }

    private fun scanner(t: Transport, lines: MutableList<String>, cancelled: () -> Boolean = { false }, stop: () -> String? = { null }): BcmScanner {
        val elm = Elm327(t) {}.also { it.connect(); it.use(Network.MS) }
        return BcmScanner(elm, { lines += it }, cancelled, stop) {}
    }

    @Test fun `demo hizli tarama`() {
        val lines = mutableListOf<String>()
        scanner(DemoTransport(0, moving = false).apply { switchOnMs = true }, lines).quick()
        assertTrue(lines.contains("Gövde (BCM): VAR"))
        assertTrue(lines.contains("Klima (HVAC): cevap yok (NO DATA)"))
        assertTrue(lines.contains("Motor (PCM): cevap yok (NO DATA)"))
        assertTrue(lines.contains("DID DE00 = 12 34 56 78"))
        assertTrue(lines.any { it.startsWith("DID DE01 = RET 33") })
        assertTrue(lines.any { it.startsWith("DID F111 = 44 45 4D 4F") })
    }

    @Test fun `hareket halinde tarama yapilmaz`() {
        val e = assertThrows(BcmScanner.Stopped::class.java) { scanner(DemoTransport(0), mutableListOf(), stop = { "hareket" }).quick() }
        assertTrue(e.message!!.contains("hareket"))
    }

    @Test fun `tarama sasi numarasini istemez ve sadece okur`() {
        val demo = DemoTransport(0, moving = false).apply { switchOnMs = true }
        val sent = mutableListOf<String>()
        val spy = object : Transport by demo {
            override fun write(data: ByteArray) { sent += String(data).trim(); demo.write(data) }
        }
        scanner(spy, mutableListOf()).full(0xF000) {}
        assertFalse(sent.contains("22F190"))
        assertTrue(sent.contains("22F191") && sent.contains("22FFFF"))
        assertTrue(sent.all { it.isEmpty() || it.startsWith("AT") || it.startsWith("22") })
    }

    @Test fun `durdurulan ve susan tarama kaldigi yeri saklar`() {
        var n = 0
        var point = -1
        assertThrows(BcmScanner.Stopped::class.java) {
            scanner(DemoTransport(0, moving = false).apply { switchOnMs = true }, mutableListOf(), cancelled = { n++ >= 250 }).full(0x1000) { point = it }
        }
        assertEquals(0x1000 + 250, point)

        val dead = ScriptTransport { c, _ -> if (c == "ATI") "ELM327 v1.5" else if (c.startsWith("AT")) "OK" else "NO DATA" }
        assertThrows(BcmScanner.Stopped::class.java) { scanner(dead, mutableListOf()).full(0x2000) { point = it } }
        assertEquals(0x2000, point)
    }

    private open class Recorder : ObdSession.Listener {
        @Volatile var live: Map<Metric, Double> = emptyMap()
        @Volatile var codes = ""
        @Volatile var scanEnd = ""
        override fun onState(state: ObdSession.State, text: String) = Unit
        override fun onLive(values: Map<Metric, Double>) { live = values }
        override fun onCodes(text: String) { codes = text }
        @Volatile var net = ""
        override fun onNetworkLive(text: String) = Unit
        override fun onNetwork(title: String, text: String) { net = "$title|$text" }
        override fun onScan(progress: BcmScanner.Progress) = Unit
        override fun onScanEnd(text: String) { scanEnd = text }
        @Volatile var lit: Set<Int> = emptySet()
        @Volatile var message = ""
        @Volatile var tested = ""
        val everLit = java.util.concurrent.ConcurrentHashMap.newKeySet<Int>()
        override fun onOutputs(outputs: List<Output>) = Unit
        override fun onLit(dids: Set<Int>) { lit = dids; everLit += dids }
        override fun onLightsMessage(text: String) { message = text }
        override fun onTested(output: Output, accepted: Boolean, text: String) { tested = "%04X %s".format(output.did, accepted) }
    }

    private fun until(what: String, check: () -> Boolean) {
        val end = System.currentTimeMillis() + 10_000
        while (!check()) { if (System.currentTimeMillis() > end) fail("Olmadı: $what"); Thread.sleep(5) }
    }

    @Test fun `oturum bastan sona ve yeniden baglanma`() {
        val r = Recorder()
        val s = ObdSession(tmp.root, { synchronized(r) { it.run() } }, 50, 3_000).apply { listener = r }
        repeat(2) {
            r.live = emptyMap(); r.codes = ""; r.scanEnd = ""
            s.connect(DemoTransport(0), true)
            until("tüm göstergeler") { r.live.keys.containsAll(Metric.entries.filter { it.gauge } + Metric.RAIL + Metric.AMBIENT) }
            until("hazır") { s.state == ObdSession.State.ON }
            s.readCodes()
            until("kodlar") { "P0401" in r.codes }
            assertTrue(r.codes, "P0380" in r.codes.substringAfter("(Ford)").substringBefore("\n\n"))
            until("hazır") { s.state == ObdSession.State.ON }
            s.switchNetwork(Network.MS)
            until("MS") { s.network == Network.MS && s.state == ObdSession.State.ON }
            s.scan(false)
            until("tarama") { r.scanEnd.startsWith("Tarama bitti") }
            s.disconnect()
            until("kapanma") { s.state == ObdSession.State.OFF }
        }
        val out = File(tmp.root, "x/out.txt")
        assertTrue(s.log.export(out))
        assertTrue(out.readText().contains("GERÇEK ARAÇ VERİSİ DEĞİL"))
    }

    @Test fun `usb cekilince oturum kapanir`() {
        val r = Recorder()
        val demo = DemoTransport(0)
        var pulled = false
        val t = object : Transport by demo {
            override fun write(data: ByteArray) { if (pulled) throw IOException("USB çekildi"); demo.write(data) }
        }
        val s = ObdSession(tmp.root, { it.run() }).apply { listener = r }
        s.connect(t, false)
        until("canlı veri") { r.live.isNotEmpty() }
        pulled = true
        until("kapanma") { s.state == ObdSession.State.OFF }
        assertEquals("USB çekildi", s.statusText)
    }

    /** Araca giden komutları kaydeden demo. */
    private class Spy(val demo: DemoTransport = DemoTransport(0)) : Transport by demo {
        val sent = java.util.concurrent.CopyOnWriteArrayList<String>()
        override fun write(data: ByteArray) { sent += String(data).trim(); demo.write(data) }
    }

    /**
     * Anahtarı kullanıcı çeviren sahte cihaz. [honest] değilse ATPB'ye OK der ama hızı değiştirmez;
     * yalnızca hafızadaki ayar işler. [flips]: uygulama isteyince anahtar MS'ye geçer.
     */
    private inner class Clone(val honest: Boolean, val flips: Boolean = true, val wired: Boolean = true) : Transport {
        override val name = "kopya"
        override val baudRates = listOf(38400)
        val sent = java.util.concurrent.CopyOnWriteArrayList<String>()
        @Volatile var onMs = false
        val memory = mutableMapOf("2A" to "38", "2C" to "E0", "2D" to "04", "2E" to "80", "2F" to "0A")
        val on = memory.mapValues { false }.toMutableMap()
        /** Hafıza ATZ ile değil, yalnızca sökülüp takılınca işler. */
        var needsReplug = false
        var ignoreC = false
        fun replug() { active = memory.filterKeys { on[it] == true } }
        private var active = mapOf<String, String>()
        private var special = 500
        private var speed = 500
        private var header = ""
        private var out = ""
        /** 125 kbit/s ile HS hattına gönderilen istek sayısı; hep sıfır kalmalı. */
        @Volatile var disturbed = 0
        override fun open() = Unit
        override fun setBaud(baud: Int) = Unit
        override fun close() = Unit
        override fun read(timeoutMs: Int): ByteArray { if (out.isEmpty()) Thread.sleep(2); return out.toByteArray().also { out = "" } }
        override fun write(data: ByteArray) {
            val c = String(data).trim(); sent += c
            if (c == "ATMA") { if (speed == 500 && !onMs) out += "2010C8000\r"; if (speed == 125 && onMs && wired) out += "2F0010203\r"; return }
            out += reply(c) + "\r\r>"
        }
        private fun reply(c: String): String {
            Regex("ATPP(2[A-F])(SV(..)|ON|OFF)").matchEntire(c)?.let { m ->
                val n = m.groupValues[1]
                if (m.groupValues[3].isNotEmpty()) memory[n] = m.groupValues[3] else on[n] = c.endsWith("ON")
                return "OK"
            }
            return when {
                c == "ATI" -> "ELM327 v1.5"
                c == "ATZ" -> { if (!needsReplug) replug(); special = if (active["2D"] == "04" && active["2C"] == "81") 125 else 500; "ELM327 v1.5" }
                c == "ATPPS" -> memory.keys.joinToString("  ") { "$it:${memory[it]} ${if (on[it] == true) "N" else "F"}" }
                c.startsWith("ATPB") -> { if (honest) special = 500 / c.takeLast(2).toInt(16); "OK" }
                c == "ATSP6" -> { speed = 500; "OK" }
                c == "ATSPB" || c == "ATTPB" -> { speed = special; "OK" }
                c == "ATSPC" -> { speed = if (ignoreC) 500 else 50; "OK" }
                c.startsWith("ATSH") -> { header = c.drop(4); "OK" }
                c.startsWith("AT") || c.isEmpty() -> "OK"
                speed == 125 && !onMs -> { disturbed++; "CAN ERROR" }
                speed == 500 && !onMs -> if (header == "7E0") "410D00" else "NO DATA"
                speed == 125 && onMs && wired -> if (header == "726") "62F1110102" else "NO DATA"
                else -> "CAN ERROR"
            }
        }
    }

    private fun enterMs(c: Clone, dir: File = tmp.newFolder()): Pair<String, Network> {
        val r = object : Recorder() {
            override fun onNetworkLive(text: String) { if ("ŞİMDİ" in text && c.flips) c.onMs = true }
        }
        val s = ObdSession(dir, { synchronized(r) { it.run() } }, 30, 2_500).apply { listener = r }
        s.connect(c, false)
        until("hazır") { s.state == ObdSession.State.ON }
        s.switchNetwork(Network.MS)
        until("sonuç") { r.net.isNotEmpty() && s.state == ObdSession.State.ON }
        val result = r.net to s.network
        s.disconnect(); until("kapanma") { s.state == ObdSession.State.OFF }
        assertEquals(0, c.disturbed)
        return result
    }

    @Test fun `ms durust cihazda dogrudan ayarla acilir`() {
        val c = Clone(honest = true)
        val (text, net) = enterMs(c)
        assertTrue(text, text.startsWith("MS hattı hazır"))
        assertEquals(Network.MS, net)
        assertTrue("hafızaya gereksiz yazma", c.sent.none { it.startsWith("ATPP2") })
    }

    @Test fun `hiz ayarini uygulamayan kopyada hafiza yolu calisir`() {
        val c = Clone(honest = false)
        val (text, net) = enterMs(c)
        assertTrue(text, text.startsWith("MS hattı hazır") && "A: " in text && "işlemiyor" in text && "MS F: " in text)
        assertEquals(Network.MS, net)
    }

    @Test fun `anahtar cevrilmezse hs hattina bozuk istek gitmez`() {
        val (text, net) = enterMs(Clone(honest = true, flips = false))
        assertTrue(text, text.startsWith("Anahtar HS'de kaldı"))
        assertEquals(Network.HS, net)
    }

    @Test fun `basarisiz olursa cihaz hafizasi eski haline doner`() {
        val c = Clone(honest = false, wired = false)
        val memory = c.memory.toMap()
        val (text, net) = enterMs(c)
        assertTrue(text, text.startsWith("MS'de cevap yok") && "CAN ERROR" in text)
        assertEquals(Network.HS, net)
        assertTrue(c.sent.contains("ATPP2CSV81"))
        assertEquals(memory, c.memory)
        assertTrue(c.on.values.none { it })
    }

    @Test fun `hafiza sokup takinca isleyen kopya ikinci denemede acilir`() {
        val c = Clone(honest = false).apply { needsReplug = true; ignoreC = true }
        val dir = tmp.newFolder()
        val memory = c.memory.toMap()
        val (first, net) = enterMs(c, dir)
        assertTrue(first, first.startsWith("Cihazı söküp tak"))
        assertEquals(Network.HS, net)
        c.replug()
        assertTrue(enterMs(c, dir).first.startsWith("MS hattı hazır"))

        // Söküp takmak da işe yaramazsa ilk değerler geri gelir.
        val stuck = Clone(honest = false).apply { needsReplug = true; ignoreC = true }
        val dir2 = tmp.newFolder()
        enterMs(stuck, dir2)
        assertTrue(enterMs(stuck, dir2).first.startsWith("Cihaz MS hızına geçmiyor"))
        assertEquals(memory, stuck.memory)
        assertTrue(stuck.on.values.none { it })
    }

    @Test fun `cikis kontrolu yalnizca bcm icin`() {
        val spy = Spy()
        val elm = Elm327(spy) {}.also { it.connect() }
        for (m in Modules.ALL - Modules.BCM) {
            elm.select(m)
            assertThrows(IllegalStateException::class.java) { elm.driveOutput(Output(0x4010, 1)) }
            assertThrows(IllegalStateException::class.java) { elm.releaseOutput(0x4010) }
        }
        assertTrue(spy.sent.none { it.startsWith("2F") })
    }

    @Test fun `tek cevap kisayolunu bilmeyen kopya cihazda da calisir`() {
        val t = ScriptTransport { c, _ ->
            when { c == "ATI" -> "ELM327 v1.5"; c.startsWith("AT") -> "OK"; c.length % 2 == 1 -> "?"; else -> "410D05" }
        }
        val elm = Elm327(t) {}.also { it.connect(); it.select(Modules.PCM) }
        repeat(5) { assertTrue(elm.request(0x01, 0x0D) is Reply.Data) }
        assertEquals(3, t.sent.count { it == "010D1" })
    }

    private fun finder(bcm: (String) -> String): OutputFinder {
        val t = ScriptTransport { c, _ -> if (c == "ATI") "ELM327 v1.5" else if (c.startsWith("AT")) "OK" else if (c.startsWith("2F")) bcm(c) else "62F1110102" }
        return OutputFinder(Elm327(t) {}.also { it.connect() }, {}, { null }) {}
    }

    @Test fun `arama hicbir cikisi calistirmaz`() {
        val spy = Spy()
        spy.demo.switchOnMs = true
        val elm = Elm327(spy) {}.also { it.connect(); it.use(Network.MS) }
        val got = mutableListOf<Int>()
        OutputFinder(elm, {}, { null }) {}.run((0x4000..0x407F).toList(), 0, {}) { got += it.did }
        assertEquals(listOf(0x4010, 0x4011, 0x4020, 0x4021, 0x4030, 0x4050), got)
        val io = spy.sent.filter { it.startsWith("2F") }
        assertTrue(io.isNotEmpty() && io.all { it.length in 8..9 && it.substring(6, 8) == "00" })
        assertEquals("1001", spy.sent.last())
        assertEquals(0x10000, OutputFinder.ORDER.toSet().size)
    }

    @Test fun `izin vermeyen bcm aramayi durdurur`() {
        val e = assertThrows(BcmScanner.Stopped::class.java) { finder { "7F2F11" }.run((0..999).toList(), 0, {}) {} }
        assertTrue(e.message!!.contains("izin vermiyor"))
        val all = assertThrows(BcmScanner.Stopped::class.java) { finder { "7F2F33" }.run((0..999).toList(), 0, {}) {} }
        assertTrue(all.message!!.contains("33"))
    }

    @Test fun `sovlar yalnizca adlandirilmis isiklari kullanir`() {
        val outs = Kind.entries.mapIndexed { i, k -> Output(i, 1, 0, k) } + Output(99, 1)
        for (s in Show.entries) for (step in 0..60) assertTrue(s.lights(step, outs).all { it.kind!!.light })
        for (s in Show.entries) for (step in 0..60) {
            s.lights(step, emptyList())
            s.lights(step, listOf(Output(1, 1, 0, Kind.LEFT)))
            s.lights(step, outs.take(2))
        }
    }

    @Test fun `isik ac kapat, sov ve kapanista birakma`() {
        val spy = Spy()
        val r = object : Recorder() {
            override fun onNetworkLive(text: String) { if ("ŞİMDİ" in text) spy.demo.switchOnMs = true }
        }
        val s = ObdSession(tmp.root, { synchronized(r) { it.run() } }, 50, 3_000).apply { listener = r }
        s.connect(spy, true)
        fun ready() = until("hazır") { s.state == ObdSession.State.ON }
        ready(); s.switchNetwork(Network.MS)
        until("MS") { s.network == Network.MS }; ready()
        s.findOutputs()
        until("arama") { r.scanEnd.startsWith("Arama bitti: 6") }; ready()
        s.test(s.outputs.first())
        until("deneme") { r.tested == "4010 true" }; ready()
        s.outputs.take(3).zip(listOf(Kind.LEFT, Kind.RIGHT, Kind.CABIN)).forEach { (o, k) -> s.label(o.copy(kind = k)) }

        val (left, right) = s.outputs
        s.toggle(left); until("sol") { r.lit == setOf(left.did) }
        s.toggle(right); until("ikisi") { r.lit == setOf(left.did, right.did) }
        Thread.sleep(2300) // oturum canlı tutulmalı
        assertTrue("3E00" in spy.sent)
        s.toggle(left); s.toggle(right); until("kapandı") { r.lit.isEmpty() }; ready()

        r.everLit.clear()
        s.play(Show.CHASE); until("hepsi sırayla") { r.everLit.size == 3 }
        s.gpsSpeed = 30.0
        until("hareket edince durur") { r.lit.isEmpty() && "hareket" in r.message }; ready()
        s.play(Show.CHASE); Thread.sleep(200); assertTrue(r.lit.isEmpty()); ready()
        s.gpsSpeed = null

        // Çalıştırılan her çıkış en sonunda bırakılmış olmalı.
        s.toggle(left); until("sol") { r.lit == setOf(left.did) }
        s.disconnect(); until("kapanma") { s.state == ObdSession.State.OFF }
        for (o in s.outputs) {
            val last = spy.sent.lastOrNull { it.startsWith("2F%04X".format(o.did)) } ?: continue
            assertEquals("00", last.substring(6, 8))
        }
        assertEquals("1001", spy.sent.last { !it.startsWith("AT") })
    }

    @Test fun `kod silme motor calisirken reddedilir`() {
        val r = Recorder()
        val spy = Spy()
        val s = ObdSession(tmp.root, { synchronized(r) { it.run() } }, 50, 3_000).apply { listener = r }
        s.connect(spy, true)
        until("hazır") { s.state == ObdSession.State.ON }
        s.clearCodes()
        until("ret") { "motoru durdur" in r.codes }
        assertTrue(spy.sent.none { it == "04" || it.startsWith("14") })
        spy.demo.engineOn = false
        until("hazır") { s.state == ObdSession.State.ON }
        s.clearCodes()
        until("silindi") { "Motor (PCM): silindi" in r.codes && "P0401" in r.codes }
        s.disconnect()
        until("kapanma") { s.state == ObdSession.State.OFF }
    }
}
