package com.fiesta.obd

import java.io.File
import java.util.concurrent.Executor
import java.util.concurrent.Executors

/** Tüm OBD trafiğini tek iş parçacığında yürütür, sonuçları [ui] üzerinden bildirir. */
class ObdSession(
    private val dir: File,
    private val ui: Executor,
    private val listenMs: Long = 1_000,
    private val msSearchMs: Long = 150_000,
) {
    /** BUSY: tarama/okuma sürüyor. LIGHTS: ışıklar uygulamanın kontrolünde. */
    enum class State { OFF, CONNECTING, ON, BUSY, LIGHTS }

    interface Listener {
        fun onState(state: State, text: String)
        fun onLive(values: Map<Metric, Double>)
        fun onCodes(text: String)
        /** Ağ değişiminin sonucu; kullanıcıya olduğu gibi gösterilir. */
        /** MS'ye geçerken anlık durum. */
        fun onNetworkLive(text: String)
        fun onNetwork(title: String, text: String)
        fun onScan(progress: BcmScanner.Progress)
        fun onScanEnd(text: String)
        /** Bulunan çıkış listesi değişti. */
        fun onOutputs(outputs: List<Output>)
        /** Şu an yanması istenen ve BCM'nin kabul ettiği çıkışlar. */
        fun onLit(dids: Set<Int>)
        fun onLightsMessage(text: String)
        /** Deneme bitti; [accepted] ise kullanıcıya ne gördüğü sorulmalı. */
        fun onTested(output: Output, accepted: Boolean, text: String)
    }

    val log = SessionLog(File(dir, "kayit"))
    var listener: Listener? = null

    // Aşağıdakiler yalnızca UI iş parçacığında değişir.
    var state = State.OFF; private set
    var statusText = "Bağlı değil"; private set
    var demo = false; private set
    @Volatile var network = Network.HS; private set

    /** MS hattında motor beynine ulaşılamaz; hızı GPS'ten arayüz bildirir (km/s). */
    @Volatile var gpsSpeed: Double? = null

    private val worker = Executors.newSingleThreadExecutor()
    private val scanResume = File(dir, "tarama-devam.txt")
    private val findResume = File(dir, "cikis-devam.txt")
    @Volatile private var closing = false
    @Volatile private var generation = 0 // eski oturumun geç bildirimi yenisini kapatmasın
    @Volatile private var stopJob = false

    @Volatile private var wanted: Set<Output> = emptySet()
    @Volatile private var show: Show? = null

    // Yalnızca worker içinde kullanılır.
    private var transport: Transport? = null
    private var elm: Elm327? = null
    private val values = mutableMapOf<Metric, Double>()
    private var supported: Set<Metric> = emptySet()
    private var slow = 0
    private var engineAnswers = true

    val scanPoint get() = read(scanResume)
    val findPoint get() = read(findResume)
    val outputs get() = store().load()

    private fun read(f: File) = runCatching { f.readText().trim().toInt() }.getOrDefault(0).coerceIn(0, 0xFFFF)
    private fun store() = OutputStore(File(dir, if (demo) "demo-cikislar.txt" else "cikislar.txt"))

    // ---- Bağlantı ----

    fun connect(t: Transport, isDemo: Boolean) {
        if (state != State.OFF) return
        demo = isDemo
        closing = false
        generation++
        network = Network.HS
        setState(State.CONNECTING, "Bağlanıyor: ${t.name}")
        listener?.onOutputs(outputs)
        worker.execute {
            guarded {
                transport = t
                log.start(isDemo, (if (isDemo) "*** DEMO - GERÇEK ARAÇ VERİSİ DEĞİL *** " else "") + "Fiesta OBD 0.8, ${t.name}")
                val e = Elm327(t, log::add)
                val version = e.connect { closing }
                elm = e
                values.clear()
                supported = emptySet()
                engineAnswers = true
                post { setState(State.ON, "$version · ${t.name}") }
                worker.execute(::poll)
            }
        }
    }

    fun disconnect() {
        if (state == State.OFF) return
        stopAll()
        closing = true
        worker.execute { shutdown("Bağlı değil") }
    }

    fun switchNetwork(target: Network) = job(State.BUSY) { e ->
        log.add("--- AĞ: ${target.title} ---")
        supported = emptySet()
        values.clear()
        if (target == Network.MS) enterMs(e) else {
            (transport as? DemoTransport)?.switchOnMs = false
            e.reset()
            e.use(Network.HS)
            network = Network.HS
        }
    }

    /**
     * Kullanıcı anahtarı MS'ye alınca USB hatlarının (DTR/RTS) ve protokolün her birleşimiyle
     * BCM'ye sorar. Bir birleşimde HS trafiği duyuluyorsa onunla 125 kbit/s'de istek gönderilmez.
     */
    private fun enterMs(e: Elm327) {
        live("Hazırlanıyor. Anahtar şimdilik HS'de kalsın…")
        fun listenHs(): Int { e.reset(); return e.listen(Elm327.HS_PROTOCOL, listenMs).count }
        e.setLines(Lines.NORMAL)
        val normal = listenHs()
        e.logStored()
        val lines = mutableListOf("HS: $normal mesaj")

        fun onHs(): Boolean {
            if (listenHs() > 0) return true
            if (normal > 0) return false
            // HS kendiliğinden konuşmuyorsa motor beynine sor.
            e.openHs()
            e.select(Modules.PCM)
            return e.request(0x01, Metric.SPEED.pid) is Reply.Data
        }

        (transport as? DemoTransport)?.switchOnMs = true
        live("ŞİMDİ cihazın anahtarını MS'ye al ve bekle…")
        val results = linkedMapOf<String, String>()
        var hsOnly = true
        var alive = false
        var rounds = 0
        val end = System.nanoTime() + msSearchMs * 1_000_000
        search@ while (rounds < 2 && System.nanoTime() < end && !stopping()) {
            hsOnly = true
            for (usb in Lines.ALL) {
                if (stopping()) break@search
                e.setLines(usb)
                if (onHs()) {
                    results["$usb"] = "HS duyuluyor"
                    if (hsOnly) live("Anahtar HS'de görünüyor ($usb). MS'ye sonuna kadar it…")
                    continue
                }
                results.remove("$usb")
                hsOnly = false
                for (format in MsSetup.FORMATS) {
                    if (stopping()) break@search
                    val setup = MsSetup(usb, format)
                    live("Deneniyor: $setup…")
                    e.reset()
                    val heard = e.listen(setup.protocol, listenMs)
                    e.msSetup = setup
                    e.use(Network.MS)
                    e.select(Modules.BCM)
                    var r: Reply = Reply.Failure("")
                    for (i in 1..2) { r = e.request(0x22, 0xF1, 0x11); if (r !is Reply.Failure) break }
                    results["$setup"] = "${heard.count} mesaj" + (heard.problem?.let { " ($it)" } ?: "") + ", " + ((r as? Reply.Failure)?.reason ?: "BCM CEVAP VERDİ")
                    if (r !is Reply.Failure) {
                        network = Network.MS
                        report("MS hattı hazır", "BCM bulundu. Şimdi Işıklar > Işıkları bul.\n\n" + summary(lines, results))
                        return
                    }
                    // NO DATA: mesajı hatta biri aldı, yani hat çalışıyor ama bu adreste kimse yok.
                    if (heard.count > 0 && r == Reply.Failure("NO DATA")) { alive = true; break@search }
                }
            }
            // Anahtar HS'deyken geçen turlar sayılmaz.
            if (!hsOnly) rounds++
        }
        if (alive) {
            network = Network.MS
            report("MS hattı canlı", "MS hattı çalışıyor ama BCM bilinen adreste değil. BCM tarama > Hızlı tarama'yı çalıştır, bütün adresleri arasın.\n\n" + summary(lines, results))
            return
        }
        e.setLines(Lines.NORMAL)
        e.reset()
        e.use(Network.HS)
        network = Network.HS
        (transport as? DemoTransport)?.switchOnMs = false
        report(
            if (stopping()) "Durduruldu" else if (hsOnly) "Anahtar HS'de kaldı" else "MS'de cevap yok",
            "Uygulama HS ağına döndü, cihazın anahtarını da HS'ye al. Kayıt sekmesinden dosyayı paylaş.\n\n" + summary(lines, results),
        )
    }

    private fun summary(lines: List<String>, results: Map<String, String>) =
        (lines + results.map { (s, r) -> "$s: $r" }).joinToString("\n")

    private fun live(text: String) {
        log.add(text)
        post { listener?.onNetworkLive(text) }
    }

    private fun report(title: String, text: String) {
        log.add("$title: ${text.replace('\n', ' ')}")
        post { listener?.onNetwork(title, text) }
    }

    // ---- Arıza kodları ----

    fun readCodes() = job(State.BUSY) { e -> val t = codes(e); post { listener?.onCodes(t) } }

    /** Silmeden önce kodları okuyup kayda geçirir. */
    fun clearCodes() = job(State.BUSY) { e ->
        val before = codes(e)
        val blocked = if (network == Network.HS) engineRunning(e) else null
        val text = if (blocked != null) blocked else {
            log.add("--- KOD SİLME ---")
            val results = present(e).map { m ->
                e.select(m)
                m.name + ": " + when (val r = e.clearCodes()) {
                    is Reply.Data -> "silindi"
                    is Reply.Negative -> "reddetti (%02X)".format(r.code)
                    is Reply.Failure -> "cevap yok"
                }
            }
            "Silme sonucu\n" + results.joinToString("\n") { "•  $it" } + "\n\nSilmeden önceki kodlar\n$before\n\nArıza sürüyorsa kod geri gelir."
        }
        post { listener?.onCodes(text) }
    }

    private fun engineRunning(e: Elm327): String? {
        e.select(Modules.PCM)
        val rpm = (e.request(0x01, Metric.RPM.pid) as? Reply.Data)?.messages?.firstNotNullOfOrNull(Metric.RPM::parse)
        return when {
            rpm == null -> "Motor beyni cevap vermedi, kod silinmedi. Kontak açık mı?"
            rpm > 0 -> "Kod silmek için motoru durdur, kontağı açık bırak."
            else -> null
        }
    }

    private fun present(e: Elm327) = Modules.ALL.filter { m ->
        e.select(m)
        (if (m == Modules.PCM) e.request(0x01, 0x00) else e.request(0x22, 0xF1, 0x11)) !is Reply.Failure
    }

    private fun codes(e: Elm327): String {
        val modules = present(e)
        if (modules.isEmpty()) return "Hiçbir modül cevap vermedi. Kontak açık mı, anahtar ${network.title} konumunda mı?"
        return modules.joinToString("\n\n") { m ->
            e.select(m)
            val ford = intArrayOf(0x19, 0x02, 0xFF)
            // Motor beyni bazı kodları (örn. P0380) yalnızca Ford'a özel sorguda bildiriyor.
            val requests = if (m == Modules.PCM) listOf("" to intArrayOf(0x03), " (bekleyen)" to intArrayOf(0x07), " (Ford)" to ford)
            else listOf("" to ford)
            requests.joinToString("\n\n") { (suffix, request) ->
                m.name + suffix + "\n" + when (val r = e.request(*request)) {
                    is Reply.Data -> r.messages.flatMap(if (request === ford) Dtc::parseUds else Dtc::parse).distinct()
                        .joinToString("\n") { "•  $it   ${Dtc.describe(it.take(5))}" }.ifEmpty { "•  Kod yok" }
                    is Reply.Negative -> "•  İsteği reddetti (%02X)".format(r.code)
                    is Reply.Failure -> "•  Okunamadı: ${r.reason}"
                }
            }
        }
    }

    // ---- Taramalar ----

    fun scan(full: Boolean) = scanJob(if (full) "GENİŞ TARAMA" else "HIZLI TARAMA") { e ->
        val scanner = BcmScanner(e, log::add, ::stopping, { stopReason(e) }) { p -> post { listener?.onScan(p) } }
        val found = if (!full) scanner.quick() else {
            scanner.full(if (demo) 0xFF00 else scanPoint) { if (!demo) scanResume.writeText("$it") }.also { if (!demo) scanResume.delete() }
        }
        "Tarama bitti: $found kayıt bulundu. Kayıt sekmesinden dosyayı paylaşabilirsin."
    }

    fun findOutputs() = scanJob("ÇIKIŞ ARAMA") { e ->
        val store = store()
        val finder = OutputFinder(e, log::add, { stopReason(e) }) { p -> post { listener?.onScan(p) } }
        finder.cancelled = ::stopping
        val dids = if (demo) (0x4000..0x407F).toList() else OutputFinder.ORDER
        val found = finder.run(dids, if (demo) 0 else findPoint, { if (!demo) findResume.writeText("$it") }) { o ->
            if (store.load().none { it.did == o.did }) store.put(o)
            val all = store.load()
            post { listener?.onOutputs(all) }
        }
        if (!demo) findResume.delete()
        "Arama bitti: $found çıkış bulundu. Listeden tek tek dene."
    }

    private fun scanJob(title: String, block: (Elm327) -> String) = job(State.BUSY) { e ->
        log.add("--- $title (${network.title}) ---")
        val result = try { block(e) } catch (s: BcmScanner.Stopped) { s.message!! }
        log.add(result)
        post { listener?.onScanEnd(result) }
    }

    private fun stopping() = stopJob || closing

    /** Araç hareketliyse sebebini döner. HS'de hız motor beyninden, MS'de GPS'ten gelir. */
    private fun stopReason(e: Elm327): String? {
        val moving = "Araç hareket ediyor. Bu işlem yalnızca park hâlinde yapılır."
        if (network == Network.MS) return if ((gpsSpeed ?: 0.0) > 5) moving else null
        e.select(Modules.PCM)
        val speed = (e.request(0x01, Metric.SPEED.pid) as? Reply.Data)?.messages?.firstNotNullOfOrNull(Metric.SPEED::parse)
        if (speed == null) log.add("Hız okunamadı")
        return if (speed != null && speed > 0) moving else null
    }

    // ---- Çıkışlar ----

    fun label(output: Output) {
        store().put(output)
        log.add("ÇIKIŞ %04X = %s".format(output.did, output.kind?.title ?: "belirsiz"))
        listener?.onOutputs(outputs)
    }

    /** Tek çıkışı kısa süre çalıştırıp bırakır. */
    fun test(output: Output) = job(State.BUSY) { e ->
        var text = stopReason(e)
        var accepted = false
        if (text == null) {
            e.select(Modules.BCM)
            e.extendedSession()
            try {
                val r = e.driveOutput(output)
                accepted = r is Reply.Data
                text = when (r) {
                    is Reply.Data -> "BCM komutu kabul etti."
                    is Reply.Negative -> "BCM reddetti (kod %02X).".format(r.code)
                    is Reply.Failure -> "Cevap yok: ${r.reason}"
                }
                if (accepted) Thread.sleep(if (demo) 100 else 1500)
            } finally {
                e.releaseOutput(output.did)
                e.defaultSession()
            }
        }
        post { listener?.onTested(output, accepted, text!!) }
    }

    fun toggle(output: Output) {
        show = null
        wanted = if (output in wanted) wanted - output else wanted + output
        startLights()
    }

    fun play(s: Show) {
        wanted = emptySet()
        show = s
        startLights()
    }

    /** Taramayı, şovu ve açık ışıkları durdurur. */
    fun stopAll() {
        stopJob = true
        show = null
        wanted = emptySet()
    }

    private fun startLights() {
        if (state == State.ON) job(State.LIGHTS, ::runLights)
    }

    private fun runLights(e: Elm327) {
        val lit = mutableMapOf<Int, Output>()
        val refused = mutableSetOf<Int>()
        var message = "Işıklar kapatıldı"
        stopReason(e)?.let { m -> stopAll(); post { listener?.onLightsMessage(m) }; return }
        val all = outputs
        e.select(Modules.BCM)
        e.extendedSession()
        val started = System.nanoTime()
        var checked = started
        var playing: Show? = null
        var showStarted = 0L
        e.quiet = true
        try {
            while (!stopping()) {
                val now = System.nanoTime()
                val s = show
                if (s != playing) { playing = s; showStarted = now }
                if ((now - (if (s != null) showStarted else started)) / 1_000_000 > (if (s != null) Show.MAX_MS else MANUAL_MAX_MS)) {
                    message = "Süre doldu, ışıklar kapatıldı"
                    break
                }
                val step = ((now - showStarted) / 1_000_000 / Show.STEP_MS).toInt()
                val target = (s?.lights(step, all) ?: wanted).filter { it.did !in refused }.associateBy { it.did }
                if (s == null && target.isEmpty()) break

                for (did in lit.keys - target.keys) { e.releaseOutput(did); lit.remove(did) }
                for ((did, o) in target) if (did !in lit) {
                    val r = e.driveOutput(o)
                    if (r is Reply.Data) lit[did] = o else {
                        refused += did
                        log.add("ÇIKIŞ %04X çalışmadı: %s".format(did, r))
                        post { listener?.onLightsMessage("${o.kind?.title}: BCM kabul etmedi") }
                    }
                }
                val snapshot = lit.keys.toSet()
                post { listener?.onLit(snapshot) }

                if (now - checked > 2_000_000_000) { // oturum 5 saniye sessizlikte düşer
                    checked = now
                    stopReason(e)?.let { message = it }
                    if (message.startsWith("Araç")) break
                    e.select(Modules.BCM)
                    if (e.keepAlive() is Reply.Failure) { message = "BCM cevap vermiyor, durduruldu"; break }
                }
                Thread.sleep(20)
            }
        } finally {
            show = null
            wanted = emptySet()
            // USB çekildiyse bunlar gitmez; BCM oturumu düşünce ışıkları kendisi bırakır.
            e.select(Modules.BCM)
            for (did in lit.keys) e.releaseOutput(did)
            e.defaultSession()
            e.quiet = false
            log.add(message)
            post { listener?.onLit(emptySet()); listener?.onLightsMessage(message) }
        }
    }

    // ---- Canlı veri ----

    private fun poll() {
        val e = elm ?: return
        if (closing) return
        guarded {
            e.quiet = true
            if (network == Network.HS) pollEngine(e) else e.voltage()?.let { values[Metric.VOLTAGE] = it }
            e.quiet = false
            val snapshot = values.toMap()
            post { listener?.onLive(snapshot) }
            if (supported.isEmpty()) Thread.sleep(1000)
            if (!closing) worker.execute(::poll)
        }
    }

    private fun pollEngine(e: Elm327) {
        e.select(Modules.PCM)
        if (supported.isEmpty()) {
            e.quiet = false // destek listesi kayda geçsin
            supported = readSupported(e)
            e.quiet = true
        }
        val extras = Metric.entries.filter { it != Metric.RPM && it != Metric.SPEED && (it in supported || it == Metric.VOLTAGE) }
        for (m in supported.filter { it == Metric.RPM || it == Metric.SPEED } + extras[slow++ % extras.size]) {
            val v = if (m == Metric.VOLTAGE) e.voltage()
            else (e.request(0x01, m.pid) as? Reply.Data)?.messages?.firstNotNullOfOrNull(m::parse)
            if (v == null) values.remove(m) else values[m] = v
            if (m == Metric.RPM && v == null) supported = emptySet() // kontak kapandı: baştan sor
        }
        val answers = supported.isNotEmpty()
        if (!answers) values.keys.retainAll(setOf(Metric.VOLTAGE))
        if (answers != engineAnswers) log.add(if (answers) "Motor beyni cevap veriyor" else "Motor beyni cevap vermiyor")
        engineAnswers = answers
    }

    private fun readSupported(e: Elm327): Set<Metric> {
        val pids = mutableSetOf<Int>()
        for (base in listOf(0x00, 0x20, 0x40)) {
            if (base != 0 && base !in pids) break
            val m = (e.request(0x01, base) as? Reply.Data)?.messages?.firstOrNull { it.size >= 6 && it[1].u() == base } ?: break
            for (i in 0 until 32) if (m[2 + i / 8].u() shr (7 - i % 8) and 1 == 1) pids += base + i + 1
        }
        return Metric.entries.filter { it.pid in pids }.toSet()
    }

    // ---- Altyapı ----

    private fun job(during: State, block: (Elm327) -> Unit) {
        if (state != State.ON) return
        stopJob = false
        setState(during, statusText)
        worker.execute {
            guarded {
                val e = elm ?: return@guarded
                (transport as? DemoTransport)?.moving = false
                try {
                    block(e)
                } finally {
                    (transport as? DemoTransport)?.moving = true
                }
                post { if (state == during) setState(State.ON, statusText) }
            }
        }
    }

    /** USB çekilirse veya cihaz susarsa oturumu temiz kapatır. */
    private fun guarded(block: () -> Unit) {
        if (closing && transport == null) return
        try {
            block()
        } catch (e: Exception) {
            log.add("HATA: $e")
            shutdown(if (closing) "Bağlı değil" else e.message ?: "Bağlantı koptu")
        }
    }

    private fun shutdown(text: String) {
        val wasOpen = transport != null
        transport?.close()
        transport = null
        elm = null
        if (wasOpen) log.stop()
        val ended = generation
        post { if (state != State.OFF && ended == generation) setState(State.OFF, text) }
    }

    private fun setState(s: State, text: String) {
        state = s
        statusText = text
        listener?.onState(s, text)
    }

    private fun post(block: () -> Unit) = ui.execute(block)

    private companion object {
        const val MANUAL_MAX_MS = 180_000L
    }
}
