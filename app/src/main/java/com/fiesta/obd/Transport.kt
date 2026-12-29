package com.fiesta.obd

import java.io.IOException

data class Lines(val dtr: Boolean, val rts: Boolean) {
    override fun toString() = "DTR${if (dtr) 1 else 0} RTS${if (rts) 1 else 0}"

    companion object {
        /** HS'nin araçta bu ayarla çalıştığı görüldü. */
        val NORMAL = Lines(dtr = true, rts = true)
        val ALL = listOf(NORMAL, Lines(true, false), Lines(false, false), Lines(false, true))
    }
}

/** OBD cihazına giden ham bayt hattı. Gerçek USB ve demo aynı arayüzü kullanır. */
interface Transport {
    val name: String

    /** Denenecek hızlar. Boş olmamalı. */
    val baudRates: List<Int>

    @Throws(IOException::class)
    fun open()

    @Throws(IOException::class)
    fun setBaud(baud: Int)

    @Throws(IOException::class)
    fun write(data: ByteArray)

    /**
     * USB çipinin DTR ve RTS uçları. Bazı HS/MS cihazlarında MS'ye geçişi RTS'ye bağlı röle yapar
     * (FORScan'deki "RTS Relay"). Desteklemeyen hatta bir şey yapmaz.
     */
    @Throws(IOException::class)
    fun setLines(lines: Lines) = Unit

    /** En fazla [timeoutMs] bekler; veri gelmezse boş dizi döner. */
    @Throws(IOException::class)
    fun read(timeoutMs: Int): ByteArray

    fun close()
}
