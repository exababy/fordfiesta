package com.fiesta.obd

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.FileProvider
import com.hoho.android.usbserial.driver.UsbSerialDriver
import java.io.File

object Colors {
    val BG = Color.parseColor("#0B0F14")
    val CARD = Color.parseColor("#151C24")
    val LINE = Color.parseColor("#26313D")
    val TEXT = Color.parseColor("#EEF3F8")
    val DIM = Color.parseColor("#93A3B3")
    val ACCENT = Color.parseColor("#3D9BFF")
    val GOOD = Color.parseColor("#3CCB7F")
    val WARN = Color.parseColor("#FFB020")
    val BAD = Color.parseColor("#FF5A52")
}

class MainActivity : Activity(), ObdSession.Listener {
    private val main = Handler(Looper.getMainLooper())
    lateinit var session: ObdSession
        private set
    private val usb by lazy { getSystemService(Context.USB_SERVICE) as UsbManager }

    private lateinit var dot: View
    private lateinit var status: TextView
    private lateinit var banner: TextView
    private lateinit var usbButton: Button
    private lateinit var demoButton: Button
    private lateinit var content: FrameLayout
    private val gauges = Metric.entries.filter { it.gauge }.associateWith { m -> lazy { GaugeView(this, m) } }
    private val tabs = mutableListOf<Button>()
    private val pages = mutableListOf<View>()
    private lateinit var gaugePage: LinearLayout
    private lateinit var gaugeGrid: LinearLayout
    private lateinit var extrasText: TextView
    private lateinit var networkButton: Button
    private lateinit var clearButton: Button
    private lateinit var lightStatus: TextView
    private lateinit var findButton: Button
    private lateinit var lightStop: Button
    private lateinit var lightGrid: LinearLayout
    private val showButtons = mutableListOf<Button>()
    private val outputButtons = mutableMapOf<Int, Button>()
    private var lit: Set<Int> = emptySet()
    private var warnedAboutTests = false
    private val gps = object : LocationListener {
        override fun onLocationChanged(l: Location) { session.gpsSpeed = if (l.hasSpeed()) l.speed * 3.6 else null }
        override fun onProviderDisabled(provider: String) { session.gpsSpeed = null }
        override fun onProviderEnabled(provider: String) = Unit
        @Deprecated("Eski Android sürümleri çağırır")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit
    }
    private lateinit var codesText: TextView
    private lateinit var codesButton: Button
    private lateinit var scanText: TextView
    private lateinit var scanStatus: TextView
    private lateinit var scanBar: ProgressBar
    private lateinit var quickButton: Button
    private lateinit var fullButton: Button
    private lateinit var stopButton: Button
    private lateinit var logText: TextView
    private val findings = ArrayDeque<String>()

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != PERMISSION) return
            val driver = pendingDriver ?: return
            pendingDriver = null
            if (usb.hasPermission(driver.device)) open(driver)
            else toast("USB izni verilmedi. Bağlanmak için izin gerekli.")
        }
    }
    private var pendingDriver: UsbSerialDriver? = null

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        session = ObdSession(filesDir, { main.post(it) })
        session.listener = this
        recordCrashes()
        setContentView(buildUi())
        // Alıcı izni sisteme yeniden sorduğu için dışarıdan sahte yayın gelse de zararsızdır.
        val filter = IntentFilter(PERMISSION)
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(usbReceiver, filter, RECEIVER_NOT_EXPORTED)
        else @Suppress("UnspecifiedRegisterReceiverFlag") registerReceiver(usbReceiver, filter)
        showTab(0)
        onState(session.state, session.statusText)
        if (state == null) connectAttached(intent)
    }

    /** Çökme olursa sebebi kayıt dosyasına düşsün; sonra sistem olağan işini yapsın. */
    private fun recordCrashes() {
        val system = Thread.getDefaultUncaughtExceptionHandler()
        val log = session.log
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching { log.add("ÇÖKME: " + error.stackTraceToString()) }
            system?.uncaughtException(thread, error)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        connectAttached(intent)
    }

    /** Uygulama ekrandan gidince ışıklar açık kalmasın. */
    override fun onStop() {
        if (session.state == ObdSession.State.LIGHTS) session.stopAll()
        super.onStop()
    }

    override fun onDestroy() {
        stopGps()
        unregisterReceiver(usbReceiver)
        session.listener = null
        session.disconnect()
        super.onDestroy()
    }

    override fun onConfigurationChanged(config: Configuration) {
        super.onConfigurationChanged(config)
        layoutGauges(config.orientation)
        onOutputs(session.outputs)
    }

    // ---- Bağlantı ----

    /** Sistem "bu USB için Fiesta OBD açılsın" dediğinde yalnızca o cihaza bağlanır. */
    private fun connectAttached(intent: Intent?) {
        if (intent?.action != UsbManager.ACTION_USB_DEVICE_ATTACHED) return
        @Suppress("DEPRECATION")
        val device = intent.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE) ?: return
        UsbTransport.findDrivers(usb).firstOrNull { it.device == device }?.let(::connect)
    }

    private fun chooseUsb() {
        val drivers = UsbTransport.findDrivers(usb)
        if (drivers.isEmpty()) {
            val seen = usb.deviceList.values.joinToString("\n") { "• " + UsbTransport.describe(it) }
            AlertDialog.Builder(this)
                .setTitle("USB OBD bulunamadı")
                .setMessage(
                    if (seen.isEmpty()) "Ekran hiçbir USB cihazı görmüyor. Bu giriş yalnızca şarj için olabilir; diğer USB girişini dene."
                    else "Ekran şu cihazları görüyor ama hiçbiri tanınan bir OBD çipi değil:\n\n$seen\n\nBu listenin fotoğrafını bana gönder."
                )
                .setPositiveButton("Tamam", null).show()
            return
        }
        // Bazı ekranların kendi içinde de USB-seri cihaz vardır; her zaman kullanıcı seçsin.
        AlertDialog.Builder(this)
            .setTitle("OBD cihazını seç")
            .setItems(drivers.map { UsbTransport.describe(it.device) }.toTypedArray()) { _, i -> connect(drivers[i]) }
            .setNegativeButton("Vazgeç", null).show()
    }

    private fun connect(driver: UsbSerialDriver) {
        if (session.state != ObdSession.State.OFF) return
        if (usb.hasPermission(driver.device)) return open(driver)
        pendingDriver = driver
        val flags = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
        usb.requestPermission(
            driver.device,
            PendingIntent.getBroadcast(this, 0, Intent(PERMISSION).setPackage(packageName), flags),
        )
    }

    private fun open(driver: UsbSerialDriver) = session.connect(UsbTransport(usb, driver), false)

    // ---- Ağ ve park koruması ----

    private fun changeNetwork() {
        val target = if (session.network == Network.HS) Network.MS else Network.HS
        if (target == Network.MS && !session.demo && !gpsAllowed()) return
        val extra = "\n\nMS'de motor verisi gelmez, göstergeler boş kalır. Aracın durduğu GPS ile kontrol edilir."
        AlertDialog.Builder(this)
            .setTitle("${target.title} ağına geç")
            .setMessage(
                if (target == Network.MS) "Araç park hâlinde, kontak açık olsun.\n\nCihazın anahtarı ŞİMDİLİK HS'DE KALSIN. Başla'ya bas; uygulama söyleyince anahtarı MS'ye al.$extra"
                else "OBD cihazının anahtarını HS konumuna al, sonra \"Aldım\"a bas."
            )
            .setPositiveButton(if (target == Network.MS) "Başla" else "Aldım") { _, _ ->
                if (target == Network.MS) startGps() else stopGps()
                session.switchNetwork(target)
            }
            .setNegativeButton("Vazgeç", null).show()
    }

    private fun gpsAllowed(): Boolean {
        if (Build.VERSION.SDK_INT < 23 || checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED) return true
        toast("MS'de aracın durduğunu GPS ile anlıyoruz. Konum iznini ver, sonra tekrar bas.")
        requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION), 1)
        return false
    }

    private fun startGps() {
        if (session.demo) return
        // GPS'i olmayan ekranlarda yalnızca kullanıcının onayına güvenilir.
        try {
            (getSystemService(LOCATION_SERVICE) as LocationManager).requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, gps)
        } catch (e: SecurityException) {
            session.log.add("GPS izni yok")
        } catch (e: IllegalArgumentException) {
            session.log.add("GPS yok")
        }
    }

    private fun stopGps() {
        (getSystemService(LOCATION_SERVICE) as LocationManager).removeUpdates(gps)
        session.gpsSpeed = null
    }

    // ---- Oturum bildirimleri ----

    override fun onState(state: ObdSession.State, text: String) {
        val on = state == ObdSession.State.ON
        val off = state == ObdSession.State.OFF
        status.text = text
        (dot.background as GradientDrawable).setColor(
            when (state) {
                ObdSession.State.OFF -> Colors.DIM
                ObdSession.State.CONNECTING -> Colors.WARN
                else -> Colors.GOOD
            }
        )
        usbButton.text = if (off) "USB bağlan" else "Bağlantıyı kes"
        demoButton.visibility = if (off) View.VISIBLE else View.GONE
        // Uzun hata metni üst satıra sığmıyor; tamamı uyarı satırında görünsün.
        val error = off && text != "Bağlı değil"
        if (error) status.text = "Bağlanamadı"
        showBanner(if (error) text else if (!off && session.demo) DEMO_TEXT else null)
        codesButton.setOn(on)
        clearButton.setOn(on)
        networkButton.visibility = if (off || state == ObdSession.State.CONNECTING) View.GONE else View.VISIBLE
        networkButton.text = "Ağ: ${session.network.title}"
        networkButton.setOn(on)
        findButton.setOn(on)
        val lightsReady = on || state == ObdSession.State.LIGHTS
        lightStop.setOn(state == ObdSession.State.LIGHTS || state == ObdSession.State.BUSY)
        showButtons.forEach { it.setOn(lightsReady) }
        outputButtons.values.forEach { it.setOn(lightsReady) }
        quickButton.setOn(on)
        fullButton.setOn(on)
        stopButton.setOn(state == ObdSession.State.BUSY)
        if (off) closeLive()
        if (off) { gauges.values.forEach { it.value.value = null }; extrasText.visibility = View.GONE; stopGps() }
    }

    override fun onLive(values: Map<Metric, Double>) {
        if (session.state == ObdSession.State.OFF) return
        gauges.forEach { (m, g) -> g.value.value = values[m] }
        val extras = values.filterKeys { !it.gauge }.toSortedMap()
        extrasText.text = extras.entries.joinToString("   ·   ") { (m, v) -> "${m.title} ${Math.round(v)} ${m.unit}" }
        extrasText.visibility = if (extras.isEmpty()) View.GONE else View.VISIBLE
        showBanner(
            when {
                session.demo -> DEMO_TEXT
                session.network == Network.MS -> "MS ağındasın: göstergeler durdu. Araç park hâlinde kalsın."
                Metric.RPM !in values -> "Cihaz bağlı ama motor beyni cevap vermiyor. Kontağı aç, cihazın anahtarını HS konumuna al."
                else -> null
            }
        )
        if (pages[LOG].visibility == View.VISIBLE) logText.text = session.log.tail()
    }

    private var liveDialog: AlertDialog? = null

    override fun onNetworkLive(text: String) {
        val d = liveDialog ?: AlertDialog.Builder(this).setTitle("MS ağına geçiliyor").setMessage(text).setCancelable(false)
            .setNegativeButton("Durdur") { _, _ -> session.stopAll() }.show().also { liveDialog = it }
        d.setMessage(text)
    }

    private fun closeLive() {
        liveDialog?.dismiss()
        liveDialog = null
    }

    override fun onNetwork(title: String, text: String) {
        closeLive()
        lightStatus.text = title
        scanStatus.text = title
        AlertDialog.Builder(this).setTitle(title).setMessage(text).setPositiveButton("Tamam", null).show()
    }

    override fun onCodes(text: String) { codesText.text = text }

    override fun onScan(progress: BcmScanner.Progress) {
        progress.text?.let {
            findings.addFirst(it)
            lightStatus.text = it
            if (findings.size > 300) findings.removeLast()
            scanText.text = findings.joinToString("\n")
        }
        if (progress.total > 0) {
            scanBar.max = progress.total
            scanBar.progress = progress.done
            val eta = progress.etaSeconds?.let { " · yaklaşık " + (if (it >= 90) "${(it + 30) / 60} dk" else "$it sn") + " kaldı" }.orEmpty()
            scanStatus.text = "${progress.done} / ${progress.total} · ${progress.found} bulgu$eta"
            lightStatus.text = scanStatus.text
        }
    }

    override fun onScanEnd(text: String) { scanStatus.text = text; lightStatus.text = text }

    // ---- Işıklar ----

    override fun onOutputs(outputs: List<Output>) {
        lightGrid.removeAllViews()
        outputButtons.clear()
        val perRow = if (resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE) 4 else 2
        val (named, unnamed) = outputs.partition { it.kind != null }
        fun section(title: String, items: List<Output>, onClick: (Output) -> Unit) {
            if (items.isEmpty()) return
            lightGrid.addView(text(title, 14f, Colors.DIM).apply { setPadding(dp(4), dp(8), 0, dp(4)) })
            items.chunked(perRow).forEach { line ->
                val r = row()
                line.forEach { o ->
                    val b = button(o.kind?.title ?: "%04X".format(o.did)) { onClick(o) }
                    b.setOnLongClickListener { askTest(o); true }
                    outputButtons[o.did] = b
                    r.addView(b, LinearLayout.LayoutParams(0, dp(64), 1f).apply { setMargins(dp(4), dp(4), dp(4), dp(4)) })
                }
                repeat(perRow - line.size) { r.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f).apply { setMargins(dp(4), 0, dp(4), 0) }) }
                lightGrid.addView(r)
            }
        }
        section("Kontroller: dokun aç/kapat, basılı tut yeniden dene", named.sortedBy { it.kind }, session::toggle)
        section("Henüz denenmedi: dokun ve ne olduğunu söyle", unnamed, ::askTest)
        if (outputs.isEmpty()) lightGrid.addView(body(LIGHT_HELP))
        onLit(lit)
        outputButtons.values.forEach { it.setOn(session.state == ObdSession.State.ON || session.state == ObdSession.State.LIGHTS) }
    }

    override fun onLit(dids: Set<Int>) {
        lit = dids
        outputButtons.forEach { (did, b) ->
            b.background = rounded(if (did in dids) Colors.WARN else Colors.LINE)
            b.setTextColor(if (did in dids) Colors.BG else Colors.TEXT)
        }
    }

    override fun onLightsMessage(text: String) { lightStatus.text = text }

    private fun askTest(output: Output) {
        if (session.state != ObdSession.State.ON) return
        if (warnedAboutTests) return test(output)
        AlertDialog.Builder(this)
            .setTitle("Denemeden önce")
            .setMessage(
                "Bu numaranın neyi çalıştıracağını bilmiyoruz. Işık yerine korna, silecek, cam veya kapı kilidi de çalışabilir.\n\n" +
                    "•  Motor kapalı, kontak açık\n•  Vites boşta, el freni çekili\n•  Camlarda, sileceklerde ve kaputta kimsenin eli yok\n•  Anahtar yanında; araç kendini kilitleyebilir\n\n" +
                    "Çıkış 1,5 saniye çalışır, sonra kendiliğinden bırakılır."
            )
            .setPositiveButton("Hepsi tamam, dene") { _, _ -> warnedAboutTests = true; test(output) }
            .setNegativeButton("Vazgeç", null).show()
    }

    private fun test(output: Output) {
        lightStatus.text = "%04X deneniyor, araca bak…".format(output.did)
        session.test(output)
    }

    override fun onTested(output: Output, accepted: Boolean, text: String) {
        lightStatus.text = "%04X: %s".format(output.did, text)
        val next = output.copy(pattern = (output.pattern + 1) % Output.PATTERNS.size)
        val choices = mutableListOf<Pair<String, () -> Unit>>()
        if (accepted) Kind.entries.forEach { k -> choices += k.title to { session.label(output.copy(kind = k)) } }
        choices += "Hiçbir şey olmadı: başka değerle dene" to { test(next) }
        choices += "Tekrar dene" to { test(output) }
        AlertDialog.Builder(this)
            .setTitle(if (accepted) "%04X: ne oldu?".format(output.did) else "%04X: %s".format(output.did, text))
            .setItems(choices.map { it.first }.toTypedArray()) { _, i -> choices[i].second() }
            .setNegativeButton("Kapat", null).show()
    }

    private fun play(show: Show) {
        if (show.lights(0, session.outputs).isEmpty() && show.lights(1, session.outputs).isEmpty()) {
            lightStatus.text = "Bu şov için önce uygun ışıkları bulup adlandır."
            return
        }
        lightStatus.text = "${show.title} oynuyor (en fazla 1 dakika)"
        session.play(show)
    }

    private fun startFinding() {
        val from = if (session.demo || session.findPoint == 0) "" else "\n\nArama %${100 * session.findPoint / 0x10000} noktasından devam edecek."
        AlertDialog.Builder(this)
            .setTitle("Işıkları bul")
            .setMessage(
                "BCM'ye hangi çıkış numaralarını tanıdığı sorulur. Bu aşamada hiçbir şey çalıştırılmaz. " +
                    "Uzun sürebilir; istediğin an durdur, sonra devam eder.\n\n" +
                    "Araç park hâlinde olsun. Akü boşalmasın diye motoru yalnızca açık havada çalıştır.$from"
            )
            .setPositiveButton("Başlat") { _, _ -> findings.clear(); lightStatus.text = "Arama başlıyor…"; session.findOutputs() }
            .setNegativeButton("Vazgeç", null).show()
    }

    private fun askClear() {
        AlertDialog.Builder(this)
            .setTitle("Arıza kodları silinsin mi?")
            .setMessage(
                "Kodlar önce okunup kayda yazılır, sonra silinir. Motor kapalı, kontak açık olmalı.\n\n" +
                    "Silmek arızayı gidermez ve bu işlem geri alınamaz. Tamire gideceksen önce silme; usta kodları görmek ister."
            )
            .setPositiveButton("Sil") { _, _ -> codesText.text = "Siliniyor…"; session.clearCodes() }
            .setNegativeButton("Vazgeç", null).show()
    }

    private fun startScan(full: Boolean) {
        if (!full) return beginScan(false)
        AlertDialog.Builder(this)
            .setTitle("Geniş tarama")
            .setMessage(
                "65.536 numara tek tek okunur; uzun sürer, kalan süre ekranda görünür. " +
                    "Araç park hâlinde ve el freni çekili olsun. Akü boşalmasın diye motoru çalıştır, ama yalnızca açık havada.\n\n" +
                    "İstediğin an durdurabilirsin, sonra kaldığı yerden devam eder." +
                    if (!session.demo && session.scanPoint > 0) "\n\nŞu an %04X numarasından devam edecek.".format(session.scanPoint) else ""
            )
            .setPositiveButton("Başlat") { _, _ -> beginScan(true) }
            .setNegativeButton("Vazgeç", null).show()
    }

    private fun beginScan(full: Boolean) {
        findings.clear()
        scanText.text = ""
        scanBar.progress = 0
        scanStatus.text = "Tarama başlıyor…"
        session.scan(full)
    }

    // ---- Kayıt ----

    private fun exportFile(): File? {
        val file = File(cacheDir, "export/$EXPORT_NAME")
        if (session.log.export(file)) return file
        toast("Henüz kayıt yok. Önce bağlan.")
        return null
    }

    private fun share() {
        val file = exportFile() ?: return
        val uri = FileProvider.getUriForFile(this, "com.fiesta.obd.files", file)
        val send = Intent(Intent.ACTION_SEND).setType("text/plain")
            .putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        send.clipData = ClipData.newRawUri("", uri)
        startActivity(Intent.createChooser(send, "Kaydı gönder"))
    }

    private fun saveToDevice() {
        val file = exportFile() ?: return
        try {
            val place = if (Build.VERSION.SDK_INT >= 29) {
                val row = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, EXPORT_NAME)
                    put(MediaStore.Downloads.MIME_TYPE, "text/plain")
                }
                val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, row)!!
                contentResolver.openOutputStream(uri)!!.use { out -> file.inputStream().use { it.copyTo(out) } }
                "İndirilenler (Download) klasörü"
            } else {
                file.copyTo(File(getExternalFilesDir(null)!!, EXPORT_NAME), overwrite = true).path
            }
            AlertDialog.Builder(this).setTitle("Kaydedildi").setMessage("$EXPORT_NAME\n\nYer: $place")
                .setPositiveButton("Tamam", null).show()
        } catch (e: Exception) {
            toast("Kaydedilemedi: ${e.message}")
        }
    }

    // ---- Ekran ----

    fun showTab(index: Int) {
        pages.forEachIndexed { i, p -> p.visibility = if (i == index) View.VISIBLE else View.GONE }
        tabs.forEachIndexed { i, b ->
            b.isSelected = i == index
            b.setTextColor(if (i == index) Colors.TEXT else Colors.DIM)
            b.background = rounded(if (i == index) Colors.LINE else Color.TRANSPARENT)
        }
        if (index == LOG) logText.text = session.log.tail().ifEmpty { "Henüz kayıt yok." }
    }

    private fun buildUi(): View {
        dot = View(this).apply { background = GradientDrawable().apply { shape = GradientDrawable.OVAL } }
        status = text("", 15f).apply { maxLines = 2 }
        usbButton = button("USB bağlan", Colors.ACCENT) {
            if (session.state == ObdSession.State.OFF) chooseUsb() else session.disconnect()
        }
        demoButton = button("Demo") { session.connect(DemoTransport(), true) }
        networkButton = button("Ağ: HS") { changeNetwork() }
        val top = row().apply {
            addView(dot, LinearLayout.LayoutParams(dp(12), dp(12)).apply { marginEnd = dp(10) })
            addView(status, LinearLayout.LayoutParams(0, -2, 1f))
            addView(networkButton, wrap())
            addView(demoButton, wrap())
            addView(usbButton, wrap())
        }
        banner = text("", 14f, Colors.WARN).apply { visibility = View.GONE; setPadding(dp(12), dp(6), dp(12), dp(6)); background = rounded(Colors.CARD) }

        gaugeGrid = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        extrasText = text("", 15f).apply { gravity = Gravity.CENTER; setPadding(dp(8), dp(6), dp(8), 0); visibility = View.GONE }
        gaugePage = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(gaugeGrid, LinearLayout.LayoutParams(-1, 0, 1f))
            addView(extrasText, LinearLayout.LayoutParams(-1, -2))
        }
        layoutGauges(resources.configuration.orientation)

        codesText = body("Bağlan ve \"Kodları oku\"ya bas. Seçili ağdaki bütün modüller okunur.\nHava yastığına hiç dokunulmaz.")
        codesButton = button("Kodları oku", Colors.ACCENT) { codesText.text = "Okunuyor…"; session.readCodes() }

        clearButton = button("Kodları sil") { askClear() }

        lightStatus = text("Işıklar BCM'den yönetilir. Önce \"Ağ\" düğmesiyle MS'ye geç, sonra ışıkları bul.", 14f, Colors.DIM)
        findButton = button("Işıkları bul", Colors.ACCENT) { startFinding() }
        lightStop = button("Durdur") { session.stopAll() }
        lightGrid = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val shows = row()
        Show.entries.forEach { s -> button(s.title) { play(s) }.also { showButtons += it; shows.addView(it, wrap()) } }
        val showScroll = HorizontalScrollView(this).apply { addView(shows); isHorizontalScrollBarEnabled = false }

        scanStatus = text("Gövde beynini (BCM) sadece okur, araçta hiçbir şeyi değiştirmez. Önce hızlı taramayı yap.", 14f, Colors.DIM)
        scanBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal)
        scanText = body("").apply { typeface = Typeface.MONOSPACE }
        quickButton = button("Hızlı tarama", Colors.ACCENT) { startScan(false) }
        fullButton = button("Geniş tarama") { startScan(true) }
        stopButton = button("Durdur") { scanStatus.text = "Durduruluyor…"; session.stopAll() }

        logText = body("").apply { typeface = Typeface.MONOSPACE; textSize = 12f }

        pages += gaugePage
        pages += page(listOf(codesButton, clearButton), codesText)
        pages += page(listOf(findButton, lightStop), lightGrid, lightStatus, showScroll)
        pages += page(listOf(quickButton, fullButton, stopButton), scanText, scanStatus, scanBar)
        pages += page(listOf(button("Paylaş", Colors.ACCENT) { share() }, button("Cihaza kaydet") { saveToDevice() }), logText)
        content = FrameLayout(this).apply { pages.forEach { addView(it, FrameLayout.LayoutParams(-1, -1)) } }

        val tabRow = row()
        listOf("Gösterge", "Arıza kodu", "Işıklar", "BCM tarama", "Kayıt").forEachIndexed { i, title ->
            val b = button(title) { showTab(i) }.apply { setPadding(dp(2), 0, dp(2), 0) }
            tabs += b
            tabRow.addView(b, LinearLayout.LayoutParams(0, dp(52), 1f).apply { setMargins(dp(3), 0, dp(3), 0) })
        }
        onOutputs(emptyList())
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Colors.BG)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            addView(top, LinearLayout.LayoutParams(-1, -2))
            addView(banner, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
            addView(content, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = dp(8); bottomMargin = dp(8) })
            addView(tabRow, LinearLayout.LayoutParams(-1, -2))
        }
    }

    private fun layoutGauges(orientation: Int) {
        val perRow = if (orientation == Configuration.ORIENTATION_LANDSCAPE) 4 else 2
        for (i in 0 until gaugeGrid.childCount) (gaugeGrid.getChildAt(i) as LinearLayout).removeAllViews()
        gaugeGrid.removeAllViews()
        gauges.values.map { it.value }.chunked(perRow).forEach { line ->
            val r = LinearLayout(this)
            line.forEach { g ->
                g.background = rounded(Colors.CARD)
                r.addView(g, LinearLayout.LayoutParams(0, -1, 1f).apply { setMargins(dp(4), dp(4), dp(4), dp(4)) })
            }
            gaugeGrid.addView(r, LinearLayout.LayoutParams(-1, 0, 1f))
        }
    }

    private fun page(buttons: List<Button>, body: View, vararg extra: View) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        addView(row().apply { buttons.forEach { addView(it, wrap()) } })
        extra.forEach { addView(it, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) }) }
        val scroll = ScrollView(this@MainActivity).apply {
            background = rounded(Colors.CARD)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            addView(body)
        }
        addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = dp(8) })
    }

    private fun showBanner(message: String?) {
        banner.text = message
        banner.visibility = if (message == null) View.GONE else View.VISIBLE
    }

    private fun Button.setOn(on: Boolean) { isEnabled = on; alpha = if (on) 1f else 0.4f }
    private fun row() = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
    private fun wrap() = LinearLayout.LayoutParams(-2, dp(52)).apply { marginEnd = dp(8) }
    private fun text(value: String, size: Float, color: Int = Colors.TEXT) =
        TextView(this).apply { text = value; textSize = size; setTextColor(color) }
    private fun body(value: String) = text(value, 16f).apply { setTextIsSelectable(true) }
    private fun button(title: String, color: Int = Colors.LINE, action: () -> Unit) = Button(this).apply {
        text = title
        isAllCaps = false
        textSize = 15f
        setTextColor(if (color == Colors.ACCENT) Colors.BG else Colors.TEXT)
        background = rounded(color)
        stateListAnimator = null
        setPadding(dp(18), 0, dp(18), 0)
        setOnClickListener { action() }
    }
    private fun rounded(color: Int) = GradientDrawable().apply { setColor(color); cornerRadius = dp(10).toFloat() }
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_LONG).show()

    private companion object {
        const val LOG = 4
        const val LIGHT_HELP = "1.  Üstteki \"Ağ\" düğmesiyle MS'ye geç; uygulama söyleyince cihazın anahtarını MS yap.\n2.  \"Işıkları bul\"a bas ve bekle.\n3.  Çıkan numaraları tek tek dene, ne yandığını seç.\n4.  Adını verdiklerin düğme olur, şovlar da onları kullanır."
        const val PERMISSION = "com.fiesta.obd.USB_PERMISSION"
        const val EXPORT_NAME = "fiesta-obd-kayit.txt"
        const val DEMO_TEXT = "DEMO: değerler uydurma, araçla bağlantı yok."
    }
}
