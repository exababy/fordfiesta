# Fiesta OBD

Ford Fiesta 1.4 TDCi (2010) için, USB ELM327 ile çalışan Android uygulaması (Android 5.0+).

- **Gösterge:** devir, hız, hararet, akü ve motorun desteklediği diğer değerler
- **Arıza kodu:** motor kodlarını okur (silmez)
- **BCM tarama:** gövde beynini sadece okuyarak tarar; araç hareket ederse durur
- **Kayıt:** tüm oturumlar dosyaya yazılır, paylaşılabilir
- **Demo:** OBD cihazı olmadan sahte verilerle çalışır

Bu sürüm araca yalnızca okuma servisleri gönderir (`Elm327.READ_ONLY_SERVICES`).
Işık kontrolü henüz yok; tarama sonuçlarına göre eklenecek.

## Derleme

Android SDK 35 ve JDK 17+ gerekir.

    ./gradlew testDebugUnitTest assembleDebug

APK: `app/build/outputs/apk/debug/app-debug.apk`

`app/debug.keystore`, güncellemeler üst üste kurulabilsin diye depoda duran bir deneme anahtarıdır; mağaza yayını için kullanılmamalıdır.
