package com.fiesta.obd

import java.io.IOException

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

    /** En fazla [timeoutMs] bekler; veri gelmezse boş dizi döner. */
    @Throws(IOException::class)
    fun read(timeoutMs: Int): ByteArray

    fun close()
}
