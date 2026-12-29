package com.fiesta.obd

import java.io.File
import java.util.concurrent.Executor
import java.util.concurrent.Executors

/** Tüm OBD trafiğini tek iş parçacığında yürütür, sonuçları [ui] üzerinden bildirir. */
class ObdSession(dir: File, private val ui: Executor) {
    enum class State { OFF, CONNECTING, ON, SCANNING }

    interface Listener {
        fun onState(state: State, text: String)
        fun onLive(values: Map<Metric, Double>)
        fun onCodes(text: String)
        fun onScan(progress: BcmScanner.Progress)
        fun onScanEnd(text: String)
    }

    val log = SessionLog(File(dir, "kayit"))
    var listener: Listener? = null

    // Aşağıdaki üçü yalnızca UI iş parçacığında değişir.
    var state = State.OFF; private set
    var statusText = "Bağlı değil"; private set
    var demo = false; private set

    private val worker = Executors.newSingleThreadExecutor()
    private val resumeFile = File(dir, "tarama-devam.txt")
    @Volatile private var closing = false
    @Volatile private var generation = 0 // eski oturumun geç bildirimi yenisini kapatmasın
    @Volatile private var stopScan = false

    // Yalnızca worker içinde kullanılır.
    private var transport: Transport? = null
    private var elm: Elm327? = null
    private val values = mutableMapOf<Metric, Double>()
    private var supported: Set<Metric> = emptySet()
    private var slow = 0
    private var engineAnswers = true

    val resumePoint: Int get() = runCatching { resumeFile.readText().trim().toInt() }.getOrDefault(0).coerceIn(0, 0xFFFF)

    fun connect(t: Transport, isDemo: Boolean) {
        if (state != State.OFF) return
        demo = isDemo
        closing = false
        generation++
        setState(State.CONNECTING, "Bağlanıyor: ${t.name}")
        worker.execute {
            guarded {
                transport = t
                log.start(isDemo, (if (isDemo) "*** DEMO - GERÇEK ARAÇ VERİSİ DEĞİL *** " else "") + "Fiesta OBD 0.1, ${t.name}")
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
        closing = true
        stopScan = true
        worker.execute { shutdown("Bağlı değil") }
    }

    fun readCodes() {
        if (state != State.ON) return
        worker.execute {
            guarded {
                val e = elm ?: return@guarded
                e.select(Modules.PCM)
                val text = listOf("Kayıtlı kodlar" to 0x03, "Bekleyen kodlar" to 0x07).joinToString("\n\n") { (title, service) ->
                    title + "\n" + when (val r = e.request(service)) {
                        is Reply.Data -> r.messages.flatMap(Dtc::parse).distinct()
                            .joinToString("\n") { "•  $it   ${Dtc.describe(it)}" }.ifEmpty { "•  Kod yok" }
                        is Reply.Negative -> "Motor beyni isteği reddetti (%02X)".format(r.code)
                        is Reply.Failure -> "Okunamadı: ${r.reason}. Kontak açık mı?"
                    }
                }
                post { listener?.onCodes(text) }
            }
        }
    }

    fun scan(full: Boolean) {
        if (state != State.ON) return
        stopScan = false
        val isDemo = demo
        setState(State.SCANNING, statusText)
        worker.execute {
            guarded {
                val e = elm ?: return@guarded
                log.add(if (full) "--- GENİŞ TARAMA ---" else "--- HIZLI TARAMA ---")
                (transport as? DemoTransport)?.moving = false
                val scanner = BcmScanner(e, log::add, { stopScan || closing }) { p -> post { listener?.onScan(p) } }
                val result = try {
                    val found = if (!full) scanner.quick() else {
                        val n = scanner.full(if (isDemo) 0 else resumePoint) { if (!isDemo) resumeFile.writeText("$it") }
                        if (!isDemo) resumeFile.delete()
                        n
                    }
                    "Tarama bitti: $found kayıt bulundu. Kayıt sekmesinden dosyayı paylaşabilirsin."
                } catch (s: BcmScanner.Stopped) {
                    s.message!!
                }
                (transport as? DemoTransport)?.moving = true
                log.add(result)
                post {
                    if (state == State.SCANNING) setState(State.ON, statusText)
                    listener?.onScanEnd(result)
                }
            }
        }
    }

    fun stopScan() { stopScan = true }

    private fun poll() {
        val e = elm ?: return
        if (closing) return
        guarded {
            // Canlı veri kaydı doldurmasın; destek listesi ise kayda geçsin.
            e.select(Modules.PCM)
            if (supported.isEmpty()) supported = readSupported(e)
            e.quiet = true
            val extras = Metric.entries.filter { it != Metric.RPM && it != Metric.SPEED && (it in supported || it == Metric.VOLTAGE) }
            val extra = extras[slow++ % extras.size]
            for (m in supported.filter { it == Metric.RPM || it == Metric.SPEED } + extra) {
                val v = if (m == Metric.VOLTAGE) e.voltage()
                else (e.request(0x01, m.pid) as? Reply.Data)?.messages?.firstNotNullOfOrNull(m::parse)
                if (v == null) values.remove(m) else values[m] = v
                if (m == Metric.RPM) {
                    if (v == null) supported = emptySet() // kontak kapandı: baştan sor
                }
            }
            e.quiet = false
            val answers = supported.isNotEmpty()
            if (!answers) values.keys.retainAll(setOf(Metric.VOLTAGE))
            if (answers != engineAnswers) log.add(if (answers) "Motor beyni cevap veriyor" else "Motor beyni cevap vermiyor")
            engineAnswers = answers
            val snapshot = values.toMap()
            post { listener?.onLive(snapshot) }
            if (!answers) Thread.sleep(1000)
            if (!closing) worker.execute(::poll)
        }
    }

    private fun readSupported(e: Elm327): Set<Metric> {
        val message = (e.request(0x01, 0x00) as? Reply.Data)?.messages?.firstOrNull { it.size >= 6 } ?: return emptySet()
        val bits = (2..5).fold(0L) { acc, i -> (acc shl 8) or message[i].u().toLong() }
        return Metric.entries.filter { it.pid in 1..32 && (bits shr (32 - it.pid)) and 1L == 1L }.toSet()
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
}
