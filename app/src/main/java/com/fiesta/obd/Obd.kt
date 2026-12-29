package com.fiesta.obd

enum class Metric(
    val title: String, val unit: String, val pid: Int, val size: Int,
    val min: Double, val max: Double, val warnAt: Double?, val decode: (IntArray) -> Double,
) {
    RPM("Devir", "d/dk", 0x0C, 2, 0.0, 5000.0, 4500.0, { (it[0] * 256 + it[1]) / 4.0 }),
    SPEED("Hız", "km/s", 0x0D, 1, 0.0, 200.0, null, { it[0].toDouble() }),
    COOLANT("Hararet", "°C", 0x05, 1, 0.0, 130.0, 110.0, { it[0] - 40.0 }),
    VOLTAGE("Akü", "V", -1, 0, 10.0, 16.0, 15.2, { 0.0 }),
    MAP("Manifold basıncı", "kPa", 0x0B, 1, 0.0, 255.0, null, { it[0].toDouble() }),
    LOAD("Motor yükü", "%", 0x04, 1, 0.0, 100.0, null, { it[0] * 100 / 255.0 }),
    INTAKE("Emme havası", "°C", 0x0F, 1, -20.0, 100.0, null, { it[0] - 40.0 }),
    MAF("Hava debisi", "g/s", 0x10, 2, 0.0, 150.0, null, { (it[0] * 256 + it[1]) / 100.0 }),

    // Göstergesi olmayan ek değerler; motor destekliyorsa alt satırda görünür.
    RUNTIME("Çalışma süresi", "dk", 0x1F, 2, 0.0, 0.0, null, { (it[0] * 256 + it[1]) / 60.0 }),
    RAIL("Yakıt rampası", "bar", 0x23, 2, 0.0, 0.0, null, { (it[0] * 256 + it[1]) / 10.0 }),
    FUEL("Yakıt", "%", 0x2F, 1, 0.0, 0.0, null, { it[0] * 100 / 255.0 }),
    SINCE_CLEAR("Kod silineli", "km", 0x31, 2, 0.0, 0.0, null, { it[0] * 256.0 + it[1] }),
    BARO("Atmosfer", "kPa", 0x33, 1, 0.0, 0.0, null, { it[0].toDouble() }),
    AMBIENT("Dış hava", "°C", 0x46, 1, 0.0, 0.0, null, { it[0] - 40.0 }),
    PEDAL("Gaz pedalı", "%", 0x49, 1, 0.0, 0.0, null, { it[0] * 100 / 255.0 });

    val gauge get() = max > min

    fun parse(message: ByteArray): Double? {
        if (message.size < 2 + size || message[1].u() != pid) return null
        return decode(IntArray(size) { message[2 + it].u() })
    }
}

object Dtc {
    /** 03/07 cevabı (CAN): servis, adet, ardından ikişer baytlık kodlar. */
    fun parse(message: ByteArray): List<String> =
        message.drop(2).chunked(2).filter { it.size == 2 }
            .map { it[0].u() to it[1].u() }
            .filter { it != 0 to 0 }
            .map { (a, b) -> code(a, b) }

    /** 19 02 cevabı: 59 02 maske, ardından 3 bayt kod + 1 bayt durum. Hiç oluşmamış kodlar atılır. */
    fun parseUds(message: ByteArray): List<String> =
        message.drop(3).chunked(4).filter { it.size == 4 && it[3].u() and 0x0D != 0 }
            .map {
                val now = if (it[3].u() and 0x01 != 0) "şu an aktif" else "geçmişte kalmış"
                "%s-%02X (%s, durum %02X)".format(code(it[0].u(), it[1].u()), it[2].u(), now, it[3].u())
            }

    private fun code(a: Int, b: Int) = "%c%X%X%02X".format("PCBU"[a shr 6], (a shr 4) and 3, a and 0xF, b)

    fun describe(code: String) = DESCRIPTIONS[code] ?: "Açıklama listede yok; kodu Ford 1.4 TDCi ile birlikte arat."

    private val DESCRIPTIONS = mapOf(
        "P0087" to "Yakıt rampası basıncı çok düşük",
        "P0088" to "Yakıt rampası basıncı çok yüksek",
        "P0101" to "Hava debimetresi (MAF) değer aralığı/performans",
        "P0102" to "Hava debimetresi (MAF) sinyali düşük",
        "P0103" to "Hava debimetresi (MAF) sinyali yüksek",
        "P0117" to "Motor suyu sıcaklık sensörü sinyali düşük",
        "P0118" to "Motor suyu sıcaklık sensörü sinyali yüksek",
        "P0128" to "Motor çalışma sıcaklığına ulaşamıyor (termostat)",
        "P0234" to "Turbo basıncı çok yüksek",
        "P0299" to "Turbo basıncı düşük",
        "P0335" to "Krank mili konum sensörü devresi",
        "P0340" to "Eksantrik mili konum sensörü devresi",
        "P0380" to "Kızdırma bujisi/ısıtıcı devresi",
        "P0401" to "EGR akışı yetersiz",
        "P0402" to "EGR akışı fazla",
        "P0500" to "Araç hız sensörü",
        "P0562" to "Sistem voltajı düşük",
        "P0563" to "Sistem voltajı yüksek",
        "P2002" to "Partikül filtresi verimi eşiğin altında",
        "P2263" to "Turbo basınç performansı",
        "U0100" to "Motor beyniyle (PCM) iletişim kaybı",
        "U0121" to "ABS modülüyle iletişim kaybı",
        "U0140" to "Gövde modülüyle (BCM) iletişim kaybı",
        "U0155" to "Gösterge paneliyle iletişim kaybı",
        "B10D5" to "Anahtar tanıma (PATS) anteni",
        "U0164" to "Klima (HVAC) modülüyle iletişim kaybı",
        "U0257" to "Ön ekran/kumanda modülüyle iletişim kaybı (orijinal ekran söküldüyse beklenir)",
        "U0401" to "Motor beyninden geçersiz veri alınmış",
    )
}

enum class Network(val title: String) { HS("HS"), MS("MS") }

object Modules {
    val PCM = Module("Motor (PCM)", 0x7E0)
    val BCM = Module("Gövde (BCM)", 0x726)

    /** Hava yastığı modülü (737) bilerek listede yok: ona hiç istek göndermiyoruz. */
    val ALL = listOf(
        PCM, BCM,
        Module("Gösterge (IPC)", 0x720),
        Module("ABS", 0x760),
        Module("Direksiyon (PSCM)", 0x730),
        Module("Klima (HVAC)", 0x733),
        Module("Ses (ACM)", 0x727),
    )
}
