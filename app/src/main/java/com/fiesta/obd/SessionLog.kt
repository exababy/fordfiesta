package com.fiesta.obd

import java.io.File
import java.io.Writer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Her bağlantı için bir kayıt dosyası. Demo kayıtları gerçek kayıtlara karışmaz. */
class SessionLog(private val dir: File) {
    private var writer: Writer? = null
    private val recent = ArrayDeque<String>()
    private val time = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    @Synchronized
    fun start(demo: Boolean, header: String) {
        stop()
        dir.mkdirs()
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.US).format(Date())
        writer = File(dir, (if (demo) "demo-" else "arac-") + stamp + ".txt").bufferedWriter()
        files("demo-").dropLast(2).forEach { it.delete() }
        files("arac-").dropLast(20).forEach { it.delete() }
        recent.clear()
        add(header)
    }

    @Synchronized
    fun add(text: String) {
        val line = "${time.format(Date())}  $text"
        recent.addLast(line)
        if (recent.size > 200) recent.removeFirst()
        // Ekran aniden kapanabilir (kontak); her satır hemen diske gitsin.
        runCatching { writer?.apply { write(line + "\n"); flush() } }
    }

    @Synchronized
    fun stop() {
        runCatching { writer?.close() }
        writer = null
    }

    @Synchronized
    fun tail(): String = recent.joinToString("\n")

    /** Tüm araç kayıtlarını tek dosyada toplar; araç kaydı yoksa demo kaydını verir. */
    @Synchronized
    fun export(target: File): Boolean {
        val sources = files("arac-").ifEmpty { files("demo-") }
        if (sources.isEmpty()) return false
        target.parentFile?.mkdirs()
        target.bufferedWriter().use { out ->
            for (f in sources) {
                out.write("===== ${f.name} =====\n")
                f.bufferedReader().use { it.copyTo(out) }
            }
        }
        return true
    }

    private fun files(prefix: String) =
        dir.listFiles { f -> f.name.startsWith(prefix) }.orEmpty().sortedBy { it.name }
}
