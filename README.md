# Fiesta OBD

Ford Fiesta 1.4 TDCi (2010) için, USB ELM327 ile çalışan Android uygulaması (Android 5.0+).

- **Gösterge:** devir, hız, hararet, akü ve motorun desteklediği diğer değerler
- **Arıza kodu:** seçili ağdaki modüllerin kodlarını okur; onayla siler (motor kapalıyken)
- **Işıklar:** BCM'nin tanıdığı çıkışları arar, tek tek denetip adlandırır, elle ve şovla çalıştırır
- **BCM tarama:** gövde beynini sadece okuyarak tarar; araç hareket ederse durur
- **Kayıt:** tüm oturumlar dosyaya yazılır, paylaşılabilir
- **Demo:** OBD cihazı olmadan sahte verilerle çalışır

## Ağlar

Motor, ABS, gösterge ve direksiyon HS hattında cevap veriyor. BCM HS'de cevap vermediği için MS
hattında (125 kbit/s) aranıyor; bunun için cihazın üzerindeki HS/MS anahtarı da çevrilmeli.

MS'ye geçerken uygulama önce HS'de dinleyerek hangi 125 kbit/s ayarının gerçekten işlediğini ölçer.
Bazı kopya ELM327'ler `ATPB` komutuna OK deyip uygulamıyor; o zaman ayar OBD cihazının kendi
hafızasına yazılır (PP 2A, 2C-2F). İşe yaramazsa önceki değerler geri konur.

## Sınırlar

Işık numaraları bilinmiyor, araçta bulunmaları gerekiyor; BCM çıkış kontrolüne izin vermeyebilir.
Çıkış komutları geçicidir ve yalnızca BCM'ye gider. Kalıcı ayar yazma, güvenlik erişimi ve yazılım
yükleme bilerek yoktur. Hava yastığı modülüne istek gönderilmez.

## Derleme

Android SDK 35 ve JDK 17+ gerekir.

    ./gradlew testDebugUnitTest assembleDebug

APK: `app/build/outputs/apk/debug/app-debug.apk`

`app/debug.keystore`, güncellemeler üst üste kurulabilsin diye depoda duran bir deneme anahtarıdır; mağaza yayını için kullanılmamalıdır.
