package com.fiesta.obd

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** Demo akışını gerçek ekranda dolaşır ve build/ekran altına görüntü bırakır. */
abstract class ScreenWalk {
    private fun all(v: View): List<View> = listOf(v) + ((v as? ViewGroup)?.let { g -> (0 until g.childCount).flatMap { all(g.getChildAt(it)) } } ?: emptyList())
    private fun MainActivity.texts() = all(window.decorView).filterIsInstance<TextView>().filter { it.isShown }
    private fun MainActivity.click(title: String) = texts().first { it.text.toString() == title }.also { assertTrue(it.isEnabled) }.performClick()
    private fun MainActivity.until(what: String, check: () -> Boolean) {
        val end = System.currentTimeMillis() + 60_000
        while (true) {
            shadowOf(Looper.getMainLooper()).idle()
            if (check()) return
            if (System.currentTimeMillis() > end) fail("Olmadı: $what")
            Thread.sleep(10)
        }
    }
    private fun MainActivity.shot(name: String) {
        shadowOf(Looper.getMainLooper()).idle()
        val v = window.decorView
        val b = Bitmap.createBitmap(v.width, v.height, Bitmap.Config.ARGB_8888)
        v.draw(Canvas(b))
        File("build/ekran").mkdirs()
        File("build/ekran/$name.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    protected fun walk(prefix: String) {
        val c = Robolectric.buildActivity(MainActivity::class.java).setup()
        val a = c.get()
        a.shot("$prefix-0-kapali")
        a.click("Demo")
        a.until("göstergeler") { a.texts().any { it.text.startsWith("DEMO:") } && all(a.window.decorView).filterIsInstance<GaugeView>().all { it.value != null } }
        a.until("yüzdeli ek değerler") { a.texts().any { "Gaz pedalı" in it.text && "Yakıt" in it.text } }
        a.shot("$prefix-1-gosterge")
        a.click("Arıza kodu"); a.click("Kodları oku")
        a.until("kodlar") { a.texts().any { "P0401" in it.text } }
        a.shot("$prefix-2-kodlar")
        fun ready() = a.until("hazır") { a.session.state == ObdSession.State.ON }
        fun dialog(button: Int) {
            shadowOf(Looper.getMainLooper()).idle()
            (org.robolectric.shadows.ShadowDialog.getLatestDialog() as android.app.AlertDialog).getButton(button).performClick()
        }
        val ok = android.content.DialogInterface.BUTTON_POSITIVE
        ready(); a.click("Ağ: HS"); dialog(ok)
        a.until("MS") { a.session.network == Network.MS }; ready()
        a.until("sonuç penceresi") { org.robolectric.shadows.ShadowDialog.getShownDialogs().size >= 2 }
        dialog(ok)
        a.click("Işıklar")
        a.shot("$prefix-5-isik-bos")
        a.click("Işıkları bul"); dialog(ok)
        a.until("arama") { a.texts().any { it.text.startsWith("Arama bitti") } }; ready()
        a.click("4010"); dialog(ok)
        a.until("deneme") { a.texts().any { "kabul etti" in it.text } }; ready()
        val kinds = listOf(Kind.LEFT, Kind.RIGHT, Kind.PARK, Kind.LOW, Kind.CABIN)
        a.session.outputs.zip(kinds).forEach { (o, k) -> a.session.label(o.copy(kind = k)) }
        a.click("Partiyi başlat")
        a.until("şov") { a.session.state == ObdSession.State.LIGHTS && a.texts().any { it.currentTextColor == Colors.BG && it.text == Kind.LEFT.title } }
        a.shot("$prefix-6-sov")
        a.click("Durdur"); ready()
        a.click("BCM tarama"); a.click("Hızlı tarama")
        a.until("tarama") { a.texts().any { it.text.startsWith("Tarama bitti") } }
        a.shot("$prefix-3-tarama")
        a.click("Kayıt")
        a.shot("$prefix-4-kayit")
        a.click("Bağlantıyı kes")
        a.until("kapanma") { a.session.state == ObdSession.State.OFF }
        c.pause().stop().destroy()
    }
}

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LandscapeScreenTest : ScreenWalk() {
    @Test @Config(sdk = [33], qualifiers = "w1024dp-h600dp-land-mdpi") fun yatayEkran() = walk("yatay")
}

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PortraitScreenTest : ScreenWalk() {
    @Test @Config(sdk = [28], qualifiers = "w480dp-h800dp-port-mdpi") fun dikeyEskiAndroid() = walk("dikey")
}
